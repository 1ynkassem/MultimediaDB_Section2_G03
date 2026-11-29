import javax.imageio.ImageIO;
import java.nio.file.*;
import java.util.*;
public class MDIPContourAudit {
    public static void main(String[] args)throws Exception {
        List<String> out=new ArrayList<>();out.add("image_id,stage,edge_iou,edge_precision,edge_recall,edge_f1");
        for(String line:Files.readAllLines(Path.of(args[0]))) {
            String[] c=line.split("\t");var clean=ImageIO.read(Path.of(c[1]).toFile());var reference=MDIPJava.cleanEdgeProxy(clean);
            for(String stage:List.of("sobel_binary","contour_opening","contour_opening_closing")){
                var test=ImageIO.read(Path.of(c[2],stage+".png").toFile());long tp=0,fp=0,fn=0;
                if(test.getWidth()!=reference.getWidth()||test.getHeight()!=reference.getHeight())throw new IllegalArgumentException("unaligned image "+c[0]);
                for(int y=0;y<test.getHeight();y++)for(int x=0;x<test.getWidth();x++){
                    boolean a=(reference.getRGB(x,y)&255)>0,b=(test.getRGB(x,y)&255)>0;
                    if(a&&b)tp++;else if(b)fp++;else if(a)fn++;
                }
                double iou=(double)tp/(tp+fp+fn),p=(double)tp/(tp+fp),r=(double)tp/(tp+fn),f=2.0*tp/(2*tp+fp+fn);
                out.add(String.format(Locale.US,"%s,%s,%.6f,%.6f,%.6f,%.6f",c[0],stage,iou,p,r,f));
            }
        }
        Files.write(Path.of(args[1]),out);
    }
}
