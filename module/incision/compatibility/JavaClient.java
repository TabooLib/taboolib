package compat;

import java.nio.file.Paths;
import java.util.Collections;
import taboolib.module.incision.annotation.Lead;
import taboolib.module.incision.dsl.ScalpelBuilder;
import taboolib.module.incision.gate.*;

/** Only the public consumer API is on the fixture compilation classpath. */
public final class JavaClient implements AdviceProxy {
    private static final String TARGET = "compat/Subject#value()I";
    private int hits;

    @Lead(scope = TARGET)
    public void before() { hits++; }

    public String getIncisionId() { return "java-before"; }
    public String getKind() { return "LEAD"; }
    public int getPriority() { return 100; }
    public String getPluginName() { return "old-java"; }
    public ClassLoader classLoader() { return getClass().getClassLoader(); }
    public Object invoke(String signature, Object self, Object[] args) {
        if (TARGET.equals(signature) && self == this && args.length == 0) before();
        return null;
    }

    public static void main(String[] args) throws Exception {
        // Fail if a packaged copy of the original runtime shadows the candidate.
        for (Class<?> type : new Class<?>[]{DefaultIncisionGate.class, Lead.class, ScalpelBuilder.class}) {
            if (!Paths.get(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toRealPath()
                    .equals(Paths.get(args[0]).toRealPath())) throw new AssertionError("unexpected origin: " + type);
        }
        Lead lead = JavaClient.class.getMethod("before").getAnnotation(Lead.class);
        if (!TARGET.equals(lead.scope()) || lead.pointcut().minMatches() != 1) throw new AssertionError("@Lead");
        JavaClient client = new JavaClient();
        IncisionGateApi gate = new DefaultIncisionGate(2);
        GlobalSutureToken token = gate.register(TARGET, client);
        if (!gate.listByPlugin(client.getPluginName()).equals(Collections.singletonList(client.getIncisionId()))) {
            throw new AssertionError("registration");
        }
        gate.dispatch(TARGET, client, new Object[0]);
        if (!gate.unregister(token)) throw new AssertionError("unregister");
        gate.dispatch(TARGET, client, new Object[0]);
        if (client.hits != 1) throw new AssertionError("hits: " + client.hits);
    }
}
