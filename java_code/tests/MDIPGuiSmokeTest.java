import javax.swing.*;
import java.awt.*;
import java.util.ArrayList;
import java.util.List;

/**
 * GUI workflow smoke test: builds the REAL MDIPDesktopGUI, selects library rows and
 * presses real buttons (doClick runs the production handlers). Needs a display
 * (on Linux CI: xvfb-run) and a populated project database.
 *
 *   java -cp <classes>:<test-classes>:<sqlite-jdbc.jar> MDIPGuiSmokeTest [<imageId> ...]
 *
 * Without image IDs (empty database, V5 T04): the window opens, the library is empty without an
 * error, and every V5 export button exists. Buttons that open modal dialogs (file chooser,
 * attack confirmation, restoration save, export status/collision) are NOT clicked here: they
 * need a person (FINAL_ACCEPTANCE_CHECKLIST.md).
 *
 * For every image ID it presses "SHOW ATTACK & FILTER LOGS" and requires all six
 * audit sections in the execution log, then presses "SYNC DESCRIPTORS".
 */
public class MDIPGuiSmokeTest {
    private static int passed = 0;

    static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError("FAIL: " + msg);
        passed++;
        System.out.println("PASS: " + msg);
    }

    static <T extends Component> List<T> find(Container root, Class<T> type) {
        List<T> out = new ArrayList<>();
        for (Component c : root.getComponents()) {
            if (type.isInstance(c)) out.add(type.cast(c));
            if (c instanceof Container k) out.addAll(find(k, type));
        }
        return out;
    }

    static JButton button(Container root, String text) {
        return find(root, JButton.class).stream().filter(b -> text.equals(b.getText())).findFirst()
                .orElseThrow(() -> new AssertionError("FAIL: button not found: " + text));
    }

    static JTextArea executionLog(Container root) {
        return find(root, JTextArea.class).stream().filter(a -> !a.isEditable()).findFirst()
                .orElseThrow(() -> new AssertionError("FAIL: execution log not found"));
    }

    static String waitFor(JTextArea log, int from, String marker, long timeoutMs) throws Exception {
        long end = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < end) {
            String[] text = new String[1];
            SwingUtilities.invokeAndWait(() -> text[0] = log.getText());
            String tail = text[0].length() > from ? text[0].substring(from) : "";
            if (tail.contains(marker)) {
                Thread.sleep(600);   // let the job finish writing
                SwingUtilities.invokeAndWait(() -> text[0] = log.getText());
                return text[0].substring(from);
            }
            Thread.sleep(200);
        }
        throw new AssertionError("FAIL: timed out waiting for '" + marker + "'");
    }

    public static void main(String[] args) throws Exception {
        MDIPDesktopGUI[] gui = new MDIPDesktopGUI[1];
        SwingUtilities.invokeAndWait(() -> {
            try {
                gui[0] = new MDIPDesktopGUI();
                gui[0].setVisible(true);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        check(gui[0].isShowing(), "GUI window opens");
        JTable table = find(gui[0].getContentPane(), JTable.class).get(0);
        JTextArea log = executionLog(gui[0].getContentPane());
        for (String b : new String[]{"EXPORT ORIGINAL IMAGE", "EXPORT ATTACKED IMAGE", "EXPORT REPAIRED IMAGE",
                "EXPORT EXPERIMENT", "EXPORT ALL VERIFIED EXPERIMENTS", "OPEN SUBMISSION IMAGES FOLDER",
                "SHOW ATTACK & FILTER LOGS", "SYNC DESCRIPTORS"}) {
            check(button(gui[0].getContentPane(), b).isEnabled(), "button '" + b + "' present and enabled");
        }
        if (args.length == 0) {
            check(table.getRowCount() == 0, "empty database: library lists 0 records without an error");
            System.out.println(passed + " GUI checks passed (empty database mode)");
            SwingUtilities.invokeAndWait(() -> gui[0].dispose());
            System.exit(0);
        }
        check(table.getRowCount() > 0, "library lists " + table.getRowCount() + " records");

        for (String arg : args) {
            long id = Long.parseLong(arg);
            int[] view = {-1};
            SwingUtilities.invokeAndWait(() -> {
                for (int r = 0; r < table.getRowCount(); r++) {
                    if (((Number) table.getValueAt(r, 0)).longValue() == id) view[0] = r;
                }
                if (view[0] >= 0) table.setRowSelectionInterval(view[0], view[0]);
            });
            check(view[0] >= 0, "image " + id + " found in the library table");
            String status = String.valueOf(table.getValueAt(view[0], 1));
            int start = log.getText().length();
            SwingUtilities.invokeAndWait(() -> button(gui[0].getContentPane(), "SHOW ATTACK & FILTER LOGS").doClick());
            String out = waitFor(log, start, "6. DIAGNOSES", 90_000);
            for (String section : new String[]{"1. RECORD", "2. LINEAGE", "3. TARGETED ATTACK AUDIT",
                    "4. FILTER-PROCESSING HISTORY", "5. RESTORATION AUDIT", "6. DIAGNOSES"}) {
                check(out.contains(section), "image " + id + " (" + status + "): section '" + section + "' shown");
            }
            check(!out.contains("is not marked poisoned"), "image " + id + ": no poisoned-only validation error");
        }

        int start = log.getText().length();
        SwingUtilities.invokeAndWait(() -> button(gui[0].getContentPane(), "SYNC DESCRIPTORS").doClick());
        String sync = waitFor(log, start, "Images:", 120_000);
        check(sync.contains("Missing: 0"), "SYNC DESCRIPTORS reports no missing descriptors");

        System.out.println(passed + " GUI checks passed");
        SwingUtilities.invokeAndWait(() -> gui[0].dispose());
        System.exit(0);
    }
}
