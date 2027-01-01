package local.yajarvis;
import android.media.*;
import android.net.*;
import android.os.SystemClock;
import android.util.Log;
import java.io.*;
public final class MaxInput {
 static final String NAME="local.yajarvis.max120.v1";
 static LocalSocket gate;
 static final short[] buf=new short[480*16];
 static int frames,peak;
 static long mark,lastSignal;
 // Room noise floor (~200-330 of 32768) must not count as signal, otherwise
 // the microphone is never released and Alice stays locked out of it.
 static final int VOICE=600;
 // After this much silence the recorder is handed back to Alice (io.sdk) and
 // StationAudio.capture parks; quiet() is the single source of that threshold.
 static final long SILENCE=6000;
 static synchronized void drop(){
  try {if(gate!=null)gate.close();}catch(Exception ignored){}
  gate=null;
 }
 static boolean quiet(){return SystemClock.elapsedRealtime()-lastSignal>SILENCE;}
 public static synchronized AudioRecord acquireMax(){
  drop();
  try{
   gate=new LocalSocket();
   gate.connect(new LocalSocketAddress(NAME));
   if(gate.getPeerCredentials().getUid()!=2000)throw new IOException("unexpected switch uid");
   gate.setSoTimeout(5500);
   if(gate.getInputStream().read()!=1)throw new IOException("microphone not released");
   frames=peak=0;mark=lastSignal=SystemClock.elapsedRealtime();
   AudioFormat f=new AudioFormat.Builder().setSampleRate(48000).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelIndexMask(65535).build();
   return new AudioRecord.Builder().setAudioSource(1).setAudioFormat(f).setBufferSizeInBytes(65536).build();
  }catch(Exception e){drop();Log.e("MaxInput","cannot acquire",e);throw new IllegalStateException(e);}
 }
 public static void releaseMax(AudioRecord a){
  try{a.release();}finally{drop();}
 }
 public static int readMax(AudioRecord a,byte[] b,int off,int len,int mode){
  int need=Math.min(len/2,160)*48;
  if(need<=0)return 0;
  int p=0;
  while(p<need){
   int n=a.read(buf,p,need-p,AudioRecord.READ_BLOCKING);
   if(n<=0){drop();return -3;}
   p+=n;
  }
  int j=off;
  for(int i=0;i<need;i+=48){
   int v=(buf[i]+buf[i+16]+buf[i+32])/3;
   peak=Math.max(peak,Math.abs(v));
   b[j++]=(byte)v;b[j++]=(byte)(v>>8);
  }
  long now=SystemClock.elapsedRealtime();
  if(peak>VOICE)lastSignal=now;
  if(now-mark>=1000){
   if(frames++<8)Log.i("MaxInput","48k/16 -> 16k mono peak="+peak);
   if(now-lastSignal>SILENCE){
    // Silence: close the gate so MaxSwitch restores Alice's RECORD_AUDIO; the
    // capture thread then releases the AudioRecord and parks (quiet()). The
    // core keeps hearing through the mic tee, so the panel stays "on air".
    if(gate!=null)drop();
   }else if(gate!=null){
    try{gate.getOutputStream().write(1);}catch(Exception e){drop();}
   }
   mark=now;peak=0;
  }
  return j-off;
 }
}
