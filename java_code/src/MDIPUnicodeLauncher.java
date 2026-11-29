import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

/** Lossless command-line argument transport for Windows Java launchers using a legacy code page.
 * The Python launcher sends only ASCII tokens; paths are decoded inside the JVM.
 * Direct Java entry points and the Swing interface remain unchanged.
 */
public final class MDIPUnicodeLauncher {
    private MDIPUnicodeLauncher() {}
    public static void main(String[] args) throws Throwable {
        System.setOut(new PrintStream(System.out, true, StandardCharsets.UTF_8));
        System.setErr(new PrintStream(System.err, true, StandardCharsets.UTF_8));
        if (args.length == 0 || !args[0].matches("MDIP[A-Za-z0-9_]+") || args[0].equals("MDIPUnicodeLauncher"))
            throw new IllegalArgumentException("Expected an MDIP Java entry point");
        String[] decoded = new String[args.length - 1];
        for (int i=1; i<args.length; i++) {
            if (!args[i].startsWith("u8_")) throw new IllegalArgumentException("Invalid encoded argument");
            decoded[i-1] = new String(Base64.getUrlDecoder().decode(args[i].substring(3)), StandardCharsets.UTF_8);
        }
        Method entry = Class.forName(args[0]).getMethod("main", String[].class);
        try { entry.invoke(null, (Object) decoded); }
        catch (InvocationTargetException e) { throw e.getCause(); }
    }
}
