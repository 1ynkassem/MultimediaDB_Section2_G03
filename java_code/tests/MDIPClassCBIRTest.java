import java.awt.image.BufferedImage;
import java.util.*;
public class MDIPClassCBIRTest {
    static void check(boolean x,String msg){if(!x)throw new AssertionError(msg);System.out.println("PASS: "+msg);}
    static double[] h(double a,double b,double c){double[] v=new double[512];v[0]=a;v[1]=b;v[2]=c;return v;}
    public static void main(String[] args){
        var a=new MDIPClassCBIR.Example(1,"dog",h(.8,.2,0));var b=new MDIPClassCBIR.Example(2,"dog",h(.65,.35,0));var c=new MDIPClassCBIR.Example(3,"cat",h(0,.2,.8));var d=new MDIPClassCBIR.Example(4,"cat",h(0,.35,.65));
        var v=MDIPClassCBIR.vote(h(.7,.3,0),List.of(a,b,c,d));
        check(v.reliable()&&v.label().equals("dog"),"independent class vote");
        check(MDIPClassCBIR.verdict(v,"cat",true,false).equals("FLAGGED"),"two corroborating signals flag");
        check(MDIPClassCBIR.verdict(v,"cat",false,false).equals("REVIEW"),"mismatch alone does not flag");
        check(MDIPClassCBIR.verdict(v,"dog",true,true).equals("NOT_FLAGGED"),"stable matching class");
        check(MDIPClassCBIR.verdict(v,"dog",false,false).equals("REVIEW"),"unstable agreement is not declared clean");
        check(!MDIPClassCBIR.vote(h(.7,.3,0),List.of(a,a,c,d)).reliable(),"duplicate cannot supply independent support");
        check(!MDIPClassCBIR.vote(h(.7,.3,0),List.of(a,b)).reliable(),"one-class gallery abstains");
        check(!MDIPClassCBIR.vote(h(.35,.3,.35),List.of(a,b,c,d)).reliable(),"ambiguous score abstains");
        var im=new BufferedImage(7,3,BufferedImage.TYPE_INT_RGB);check(Math.abs(Arrays.stream(MDIPClassCBIR.histogram(im)).sum()-1)<1e-12,"normalized histogram regardless of dimensions");
    }
}
