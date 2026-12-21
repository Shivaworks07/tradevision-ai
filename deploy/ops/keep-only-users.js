// Keeps the accounts listed in KEEP (comma-separated emails) and any admin account, and deletes
// every other account with everything it owns. Dry run unless APPLY=yes. Never touches the
// audit log, which is hash-chained. Usage: see deploy/README.md, "Removing accounts".
const KEEP = (process.env.KEEP || "").split(",").map(e => e.trim().toLowerCase()).filter(Boolean);
if (!KEEP.length) { print("STOP: set KEEP to the emails to keep. Nothing changed."); quit(1); }
const APPLY = process.env.APPLY === "yes";
const SKIP = ["broker_audit_log", "audit_chain_checkpoints", "admin_actions", "users"];
const d = db.getSiblingDB("trade_vision");
const hex = (id) => (id && id.toHexString) ? id.toHexString() : String(id);
const users = d.users.find({}, { email: 1, role: 1 }).toArray();
const found = KEEP.filter(e => users.some(u => (u.email || "").toLowerCase() === e));
if (found.length !== KEEP.length) {
  print("STOP: not found: " + KEEP.filter(e => !found.includes(e)).join(", ") + ". Nothing changed.");
  quit(1);
}
const keep = users.filter(u => KEEP.includes((u.email || "").toLowerCase()) || u.role === "ADMIN");
const gone = users.filter(u => !keep.includes(u));
print("KEEP:   " + keep.map(u => u.email + (u.role === "ADMIN" ? " (admin)" : "")).join(", "));
print("DELETE: " + (gone.map(u => u.email || hex(u._id)).join(", ") || "nobody"));
const userIds = gone.map(u => hex(u._id));
const credIds = d.broker_credentials.find({ userId: { $in: userIds } }, { _id: 1 }).toArray().map(c => hex(c._id));
const posIds = d.positions.find({ $or: [{ userId: { $in: userIds } }, { credentialId: { $in: credIds } }] }, { _id: 1 })
  .toArray().map(p => hex(p._id));
const owned = { $or: [{ userId: { $in: userIds } }, { credentialId: { $in: credIds } }, { positionId: { $in: posIds } }] };
const names = d.getCollectionNames().filter(n => !n.startsWith("system.") && !SKIP.includes(n)).sort();
names.sort((a, b) => (b === "broker_credentials") - (a === "broker_credentials")); // stop the bot on them first
let total = 0;
for (const n of names) {
  const c = d.getCollection(n).countDocuments(owned);
  if (!c) continue;
  total += c;
  if (APPLY) d.getCollection(n).deleteMany(owned);
  print((APPLY ? "deleted " : "would delete ") + c + " from " + n);
}
const u = gone.length;
if (APPLY && u) d.users.deleteMany({ _id: { $in: gone.map(x => x._id) } });
print((APPLY ? "deleted " : "would delete ") + u + " from users");
print(APPLY ? "DONE." : "DRY RUN ONLY: nothing was changed.");
