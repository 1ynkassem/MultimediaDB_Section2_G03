import java.lang.reflect.Method;
import java.lang.reflect.InvocationTargetException;

/** Read-only Java smoke tests for strict Python JSON parameter matching. */
public class MDIPAttackMetadataSmoke {
    static Object invoke(String method, String json, String key) throws Exception {
        Method m = MDIPGuidedAttack.class.getDeclaredMethod(method, String.class, String.class);
        m.setAccessible(true);
        return m.invoke(null, json, key);
    }
    static void expect(boolean good, String message) {
        if (!good) throw new AssertionError(message);
        System.out.println("[PASS] " + message);
    }
    public static void main(String[] ignored) throws Exception {
        String json = "{\"seed\": 42, \"epsilon_pixels\": 8, \"steps\": 10, \"alpha\": 0.0031372549019607846}";
        expect(((Integer)invoke("metadataInt",json,"seed")) == 42, "Seed is read from actual JSON");
        expect(((Integer)invoke("metadataInt",json,"steps")) == 10, "Steps read correctly");
        expect(((Integer)invoke("metadataInt",json,"epsilon_pixels")) == 8, "Epsilon reads correctly");
        double alpha=(Double)invoke("metadataDouble",json,"alpha");
        expect(Math.abs(alpha-(8.0/255/10))<1e-12,"Alpha matches epsilon/255/steps");
        boolean denied=false;
        try {invoke("metadataInt",json,"missing_seed");}
        catch (InvocationTargetException e) { denied=e.getCause() instanceof IllegalStateException; }
        expect(denied,"Missing metadata is rejected");
        expect(Math.abs(MDIPGuidedAttack.expectedAlpha(8,10,1.0)-(8.0/255/10))<1e-12,"Legacy factor 1.0 = eps/steps");
        expect(Math.abs(MDIPGuidedAttack.expectedAlpha(8,10,2.5)-(2.5*8.0/255/10))<1e-12,"PGD factor 2.5 = 2.5*eps/steps");
        expect(Math.abs(MDIPGuidedAttack.expectedAlpha(4,1,2.5)-(4.0/255))<1e-12,"Single step is capped at eps (FGSM)");
        System.out.println("MDIP attack JSON/parameter smoke: 8 passed / 0 failed");
    }
}
