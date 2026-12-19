#!/usr/bin/env bash
# One-time setup of a fresh Ubuntu 24.04 server (AWS Lightsail, Mumbai) for TradeVision.
# Run as root, once:
#
#   sudo bash server-setup.sh "<the deploy public key, one line: ssh-ed25519 AAAA... github-deploy>"
#
# What it does:
#   - updates the system and turns on automatic security updates
#   - installs Docker and the Compose plugin (Ubuntu's own packages)
#   - adds 2 GB of swap, so a memory spike slows the app instead of killing it
#   - firewall: only SSH (22), HTTP (80) and HTTPS (443) are open
#   - SSH: keys only, no passwords, no root login; fail2ban blocks repeated failed logins
#   - creates the "deploy" user GitHub Actions logs in as, allowed to run Docker
#   - creates /opt/tradevision, owned by deploy
# Safe to run again: each step checks whether it is already done.
set -euo pipefail

DEPLOY_KEY="${1:-}"
if [[ $EUID -ne 0 ]]; then echo "Run as root (sudo)." >&2; exit 1; fi
if [[ -z "$DEPLOY_KEY" || "$DEPLOY_KEY" != ssh-* ]]; then
  echo "Usage: sudo bash server-setup.sh \"ssh-ed25519 AAAA... github-deploy\"" >&2
  exit 1
fi

export DEBIAN_FRONTEND=noninteractive

echo "==> System updates"
apt-get update -q
apt-get upgrade -yq
apt-get install -yq docker.io docker-compose-v2 ufw fail2ban unattended-upgrades wget
dpkg-reconfigure -f noninteractive unattended-upgrades
systemctl enable --now docker

echo "==> Swap (2 GB)"
if ! grep -q "^/swapfile " /proc/swaps; then
  fallocate -l 2G /swapfile
  chmod 600 /swapfile
  mkswap /swapfile
  swapon /swapfile
  grep -q '^/swapfile' /etc/fstab || echo '/swapfile none swap sw 0 0' >> /etc/fstab
fi
sysctl -w vm.swappiness=10 >/dev/null
echo 'vm.swappiness=10' > /etc/sysctl.d/99-tradevision.conf

echo "==> Firewall"
ufw default deny incoming
ufw default allow outgoing
ufw allow 22/tcp
ufw allow 80/tcp
ufw allow 443/tcp
ufw allow 443/udp
ufw --force enable

echo "==> SSH: keys only"
cat > /etc/ssh/sshd_config.d/99-tradevision.conf <<'SSHD'
PasswordAuthentication no
KbdInteractiveAuthentication no
PermitRootLogin no
SSHD
systemctl reload ssh || systemctl reload sshd
systemctl enable --now fail2ban

echo "==> deploy user"
id deploy >/dev/null 2>&1 || useradd -m -s /bin/bash deploy
usermod -aG docker deploy
install -d -m 700 -o deploy -g deploy /home/deploy/.ssh
touch /home/deploy/.ssh/authorized_keys
grep -qxF "$DEPLOY_KEY" /home/deploy/.ssh/authorized_keys || echo "$DEPLOY_KEY" >> /home/deploy/.ssh/authorized_keys
chown deploy:deploy /home/deploy/.ssh/authorized_keys
chmod 600 /home/deploy/.ssh/authorized_keys

echo "==> /opt/tradevision"
install -d -m 750 -o deploy -g deploy /opt/tradevision

echo
echo "Done. Next: put .env in /opt/tradevision (see deploy/README.md, step 5)."
echo "This server's SSH host key, for the DEPLOY_KNOWN_HOSTS secret:"
ssh-keyscan -t ed25519 localhost 2>/dev/null | sed "s/^localhost/$(curl -s --max-time 5 https://checkip.amazonaws.com || echo '<static-ip>')/"
