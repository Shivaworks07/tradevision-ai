package com.tradevision.service;
import com.tradevision.service.broker.dto.Candle; import org.junit.jupiter.api.Test; import java.io.*; import java.nio.file.*; import java.util.*;
class ScratchCallDumpTest {
  static final Path L=Path.of(System.getProperty("learn"));
  static double ret(List<Candle> c,int i,int n){return c.get(i).close()/c.get(Math.max(0,i-n)).close()-1;}
  static double sma(List<Candle> c,int i,int n){double s=0;for(int k=i-n+1;k<=i;k++)s+=c.get(k).close();return s/n;}
  static void dump(String out,String sym,List<Candle> c,boolean[] ok,int w,int hz,double min){
    var e=new ServerSignalEngine(); var b=new StringBuilder();
    for(int i=w;i+hz<=c.size();i++){ int p=i-1; if(ok!=null&&!ok[p])continue; ServerSignalEngine.Signal s; try{s=e.analyze(c.subList(i-w,i));}catch(RuntimeException x){continue;}
      if(!"LONG".equals(s.direction())||s.confidence()<min)continue; var t=CallSimulator.play(c,i,hz,0,true,s); if(t==null)continue; double en=c.get(i).open(),px=c.get(p).close();
      double hi=0,lo=1e18;for(int k=p-w+1;k<=p;k++){hi=Math.max(hi,c.get(k).high());lo=Math.min(lo,c.get(k).low());} double cd=c.get(p).high()-c.get(p).low();
      int pat=0;for(String q:s.patterns())if(q.contains("Hammer")||q.contains("Bullish")||q.contains("Morning")||q.contains("Piercing")||q.contains("Soldiers")||q.contains("Bottom"))pat++;
      b.append(sym).append(',').append(c.get(p).time());
      for(double x:new double[]{t.rAllAtTarget(),t.rHalfAndTrail(),Math.abs(s.entry()-s.stopLoss())/en,c.get(Math.min(i+20,c.size()-1)).open()/en-1,t.target1First()?1:0,t.bars(),s.confidence(),s.bullScore(),s.bearScore(),s.net(),s.atrPercent(),s.rsi14(),s.macdBull()?1:0,s.volumeRatio(),pat,Math.abs(s.entry()-s.stopLoss())/px/(s.atrPercent()/100),
        ret(c,p,1),ret(c,p,5),ret(c,p,20),ret(c,p,60),ret(c,p,w-1),px/sma(c,p,20)-1,px/sma(c,p,50)-1,px/sma(c,p,100)-1,px/hi-1,px/lo-1,cd>0?(px-c.get(p).low())/cd:.5})b.append(',').append(String.format("%.6g",x)); b.append('\n'); }
    synchronized(ScratchCallDumpTest.class){try{Files.writeString(L.resolve("out/"+out+".csv"),b,StandardOpenOption.CREATE,StandardOpenOption.APPEND);}catch(IOException x){throw new UncheckedIOException(x);}} }
  static double D(String s){return Double.parseDouble(s.trim());}
  @Test void stock() throws Exception { long t0=System.currentTimeMillis(); List<Path> f; try(var s=Files.list(L.resolve("stk"))){f=s.toList();}
      f.parallelStream().forEach(p->{try{List<Candle> c=new ArrayList<>();var ls=Files.readAllLines(p);boolean[] ok=new boolean[ls.size()];for(int i=0;i<ls.size();i++){String[] x=ls.get(i).split(",");c.add(new Candle(Long.parseLong(x[0])*1000,D(x[1]),D(x[2]),D(x[3]),D(x[4]),D(x[5])));ok[i]=x[6].equals("1");}
        if(c.get(c.size()-1).time()<1796083200000L){Candle z=c.get(c.size()-1);ok=Arrays.copyOf(ok,ok.length+61);for(int i=1;i<=61;i++)c.add(new Candle(z.time()+i*86400000L,z.close(),z.close(),z.close(),z.close(),0));} dump("stockD",p.getFileName().toString().replace(".csv",""),c,ok,248,60,55);}catch(IOException e){throw new UncheckedIOException(e);}}); System.out.println("DUMP stock s "+(System.currentTimeMillis()-t0)/1000); }
  @Test void crypto() throws Exception { long t0=System.currentTimeMillis(); List<Path> f; try(var s=Files.list(Path.of(System.getProperty("multi")))){f=s.filter(x->x.toString().endsWith("USDT.json")).toList();}
      f.parallelStream().forEach(p->{try{List<Candle> c=new ArrayList<>();String js=Files.readString(p);for(String r:js.substring(2,js.length()-2).split("\\], ?\\[")){String[] x=r.split(",");c.add(new Candle(Long.parseLong(x[0].trim())*1000,D(x[1]),D(x[2]),D(x[3]),D(x[4]),D(x[5])));}
        String sy=p.getFileName().toString().replace("USDT.json","");long q=900_000;
        for(int m:new int[]{1,2,4,16}){var a=m==1?c:CallSimulator.aggregate(c,q,q*m);String tf=m==1?"15m":m==2?"30m":m==4?"1h":"4h";dump("c"+tf,sy,a,null,HistoricalReplayService.SCAN_WINDOW,CallSimulator.horizonBars(tf),55);}}catch(IOException e){throw new UncheckedIOException(e);}}); System.out.println("DUMP crypto s "+(System.currentTimeMillis()-t0)/1000); }
}
