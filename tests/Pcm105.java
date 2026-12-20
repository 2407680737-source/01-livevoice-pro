import java.nio.*;
import java.nio.file.*;
import com.livevoice.studio.SpokenLevel;
public class Pcm105 {
    static double rms(short[] data) {
        double energy=0;
        for(short x:data)energy+=(double)x*x;
        return Math.sqrt(energy/data.length);
    }
    public static void main(String[] args)throws Exception{
        for(String name:args){
            String[] f=Path.of(name).getFileName().toString().split("_");
            int hz=Integer.parseInt(f[0]),ch=Integer.parseInt(f[1]);
            var input=ByteBuffer.wrap(Files.readAllBytes(Path.of(name))).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer();
            short[] out=new short[input.remaining()];
            input.get(out);
            if(out.length%ch!=0||out.length<=hz*ch)throw new Exception("framing or length");
            double before=rms(out);
            SpokenLevel.INSTANCE.balance(out,hz,ch,1.0f);
            double after=rms(out);
            int peak=0;
            for(short v:out)peak=Math.max(peak,Math.abs((int)v));
            if(!(before>150 && after>150 && peak<=31000 && out[0]==0 && out[out.length-1]==0))throw new Exception("level or fade");
            System.out.printf("PASS %d Hz, %d channels, %d frames, RMS %.0f -> %.0f, peak %d%n",hz,ch,out.length/ch,before,after,peak);
        }
    }
}
