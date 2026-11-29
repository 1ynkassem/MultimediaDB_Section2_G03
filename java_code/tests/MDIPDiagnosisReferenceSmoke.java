import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.lang.reflect.*;
import java.nio.file.*;
import java.sql.*;
import java.util.*;

/** Isolated regression test for MDIPDiagnosis's actual reference selection method.
 * Uses a fake JDBC connection, so it does not read or alter data/mdip.sqlite.
 */
public final class MDIPDiagnosisReferenceSmoke {
    private record ImageRow(long id, Long parent, String status, String label, Path file) {}
    private final Map<Long,ImageRow> rows = new LinkedHashMap<>();
    private final Path root;
    private int checks;
    private MDIPDiagnosisReferenceSmoke(Path root) { this.root=root; }

    private static Object defaultValue(Class<?> type) {
        if (type == boolean.class) return false;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == double.class) return 0.0;
        return null;
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler);
    }

    private ResultSet resultSet(List<Map<String,Object>> rows) {
        final int[] cursor={-1};
        return proxy(ResultSet.class, (p,m,a)-> {
            String name=m.getName();
            if (name.equals("next")) return ++cursor[0] < rows.size();
            if (name.equals("close")) return null;
            if (name.equals("getLong") || name.equals("getString") || name.equals("getObject")) {
                if (cursor[0]<0 || cursor[0]>=rows.size()) throw new SQLException("No current row");
                Map<String,Object> row=rows.get(cursor[0]);
                String key=(a[0] instanceof Integer) ? String.valueOf(a[0]) : (String)a[0];
                Object v=row.get(key);
                if (name.equals("getLong")) return v==null ? 0L : ((Number)v).longValue();
                if (name.equals("getString")) return v==null ? null : v.toString();
                return v;
            }
            if (name.equals("wasNull")) return false;
            if (name.equals("isClosed")) return false;
            return defaultValue(m.getReturnType());
        });
    }

    private PreparedStatement statement(String sql) {
        final long[] id={-1};
        return proxy(PreparedStatement.class, (p,m,a)-> {
            switch(m.getName()) {
                case "setLong": id[0]=(long)a[1]; return null;
                case "executeQuery": {
                    List<Map<String,Object>> found=new ArrayList<>();
                    ImageRow r=rows.get(id[0]);
                    if (sql.contains("SELECT parent_id")) {
                        if(r!=null) found.add(Map.of("1",r.parent==null?"NULL":r.parent));
                    } else if (sql.contains("SELECT status")) {
                        if(r!=null) found.add(Map.of("1",r.status));
                    } else if (sql.contains("SELECT known_label, file_path")) {
                        if(r!=null) found.add(Map.of("known_label",r.label,"file_path",r.file.toString()));
                    } else if (sql.contains("FROM images") &&
                            sql.contains("status='clean'") && sql.contains("id<>?")) {
                        // Accept both the original SQL and the aliased version, which adds
                        // 'i.' and an optional clean-control exclusion. No live DB access.
                        for (ImageRow im : rows.values()) {
                            if (im.status.equalsIgnoreCase("clean") && im.id != id[0]) {
                                found.add(Map.of("id", im.id, "known_label", im.label,
                                        "file_path", im.file.toString()));
                            }
                        }
                    } else {
                        throw new AssertionError("Unexpected SQL: "+sql);
                    }
                    // Convert fake NULL to real null for getObject(1).
                    if (sql.contains("SELECT parent_id") && r!=null && r.parent==null) {
                        found.clear();
                        HashMap<String,Object> one=new HashMap<>(); one.put("1",null); found.add(one);
                    }
                    return resultSet(found);
                }
                case "close": return null;
                default: return defaultValue(m.getReturnType());
            }
        });
    }

    private Connection connection() {
        return proxy(Connection.class, (p,m,a)-> {
            if(m.getName().equals("prepareStatement")) return statement((String)a[0]);
            if(m.getName().equals("close")) return null;
            return defaultValue(m.getReturnType());
        });
    }

    private void add(long id, Long parent, String status, int size, int tone) throws IOException {
        Path file=root.resolve("img_"+id+".png");
        BufferedImage im=new BufferedImage(size,size,BufferedImage.TYPE_INT_RGB);
        int rgb=(tone<<16)|(tone<<8)|tone;
        for(int y=0;y<size;y++) for(int x=0;x<size;x++) im.setRGB(x,y,rgb);
        ImageIO.write(im,"png",file.toFile());
        rows.put(id,new ImageRow(id,parent,status,"zebra",file));
    }

    private Long chosen(long id) throws Exception {
        var stored=Class.forName("MDIPDiagnosis$Stored");
        Constructor<?> constructor=stored.getDeclaredConstructor(long.class,String.class,Path.class);
        constructor.setAccessible(true);
        ImageRow r=rows.get(id);
        Object input=constructor.newInstance(id,r.label,r.file);
        Method choose=MDIPDiagnosis.class.getDeclaredMethod("cleanAncestorOrClosest",Connection.class,Path.class,stored,BufferedImage.class);
        choose.setAccessible(true);
        Object result=choose.invoke(null,connection(),root,input,ImageIO.read(r.file.toFile()));
        if(result==null) return null;
        Method image=result.getClass().getDeclaredMethod("image"); image.setAccessible(true);
        Object selected=image.invoke(result);
        Method selectedId=stored.getDeclaredMethod("id"); selectedId.setAccessible(true);
        return (long)selectedId.invoke(selected);
    }

    private void expect(long image, Long expected) throws Exception {
        Long actual=chosen(image);
        if(!Objects.equals(actual,expected)) throw new AssertionError("image "+image+" expected reference "+expected+" but got "+actual);
        checks++;
        System.out.println("[PASS] image "+image+" -> clean reference "+actual);
    }

    public static void main(String[] args) throws Exception {
        Path temp=Files.createTempDirectory("mdip-ref-test-");
        MDIPDiagnosisReferenceSmoke t=new MDIPDiagnosisReferenceSmoke(temp);
        // Parent 1 visually close to input, unrelated clean 3 an exact histogram match.
        t.add(1,null,"clean",16,20);
        t.add(2,1L,"poisoned",16,25);
        t.add(3,null,"clean",16,25);
        t.add(4,2L,"restored",16,27);
        t.add(5,null,"clean",16,25);
        t.add(6,7L,"poisoned",16,25);
        t.add(7,6L,"poisoned",16,25);
        t.add(8,1L,"poisoned",24,25);
        t.add(9,99L,"poisoned",16,25);
        t.expect(2,1L); // Prefer known parent over identical unrelated clean image 3.
        t.expect(4,1L); // Walk through poisoned parent up to root.
        t.expect(5,3L); // Parentless image: closest-image CBIR fallback.
        t.expect(6,null); // Cycle must fail closed.
        t.expect(8,null); // Misalignment must not choose unrelated reference.
        t.expect(9,null); // Broken lineage must not choose unrelated reference.
        System.out.println("MDIP diagnosis-reference smoke: "+t.checks+" passed / 0 failed");
    }
}
