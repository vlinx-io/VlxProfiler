package io.vlinx.profiler.agent.probe;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests {@link ProbeGuard}: blocks classes whose loader cannot resolve the agent and rejects
 * custom probe patterns entering JDK or internal profiler packages.
 */
class ProbeGuardTest {

    /** Application class loader, which has the agent on its class path. */
    private static final ClassLoader APP_LOADER = ProbeGuardTest.class.getClassLoader();

    @Test
    void forbidsClassesLoadedByBootstrapClassLoader() {
        // loader == null denotes the bootstrap class loader, which cannot resolve agent classes.
        assertTrue(ProbeGuard.isForbidden(null, "java/lang/String"));
        assertTrue(ProbeGuard.isForbidden(null, "jdk/internal/misc/Unsafe"));
        assertTrue(ProbeGuard.isForbidden(null, "sun/nio/ch/IOUtil"));
        assertTrue(ProbeGuard.isForbidden(null, "com/sun/crypto/provider/AESCipher"));
        // javax.naming lives in a bootstrap-defined module.
        assertTrue(ProbeGuard.isForbidden(null, "javax/naming/Context"));
        // Even an application-looking package name is unreachable if loaded by the bootstrap loader.
        assertTrue(ProbeGuard.isForbidden(null, "com/acme/rpc/AcmeInvoker"));
        assertTrue(ProbeGuard.isForbidden(null, null));
    }

    @Test
    void forbidsClassesLoadedByPlatformClassLoader() {
        // Platform class loader is the parent of the system class loader and cannot see the agent.
        // Modules like java.sql, javax.sql, and javax.script are defined here.
        ClassLoader platform = ClassLoader.getPlatformClassLoader();
        assertTrue(ProbeGuard.isForbidden(platform, "javax/sql/DataSource"));
        assertTrue(ProbeGuard.isForbidden(platform, "java/sql/DriverManager"));
        assertFalse(ProbeGuard.seesAgentClasses(platform));
    }

    @Test
    void allowsJavaxClassesLoadedByApplicationClassLoader() {
        // In Servlet 4 and earlier (Tomcat 9, Jetty 9), javax.servlet is loaded by the application
        // class loader and can resolve agent classes normally.
        assertFalse(ProbeGuard.isForbidden(APP_LOADER, "javax/servlet/http/HttpServlet"));
        assertFalse(ProbeGuard.isForbidden(APP_LOADER, "javax/servlet/Servlet"));
        assertFalse(ProbeGuard.isForbidden(APP_LOADER, "com/acme/rpc/AcmeInvoker"));
        assertFalse(ProbeGuard.isForbidden(APP_LOADER, "org/apache/dubbo/rpc/RpcInvocation"));
        assertFalse(ProbeGuard.isForbidden(APP_LOADER, "javassist/CtClass"));
    }

    @Test
    void forbidsProfilerClassesRegardlessOfClassLoader() {
        // Profiler classes share the system class loader with the application and must be blocked
        // by package prefix to prevent infinite recursion in ProbeRuntime.onEnter.
        assertTrue(ProbeGuard.isForbidden(APP_LOADER,
                "io/vlinx/profiler/agent/probe/ProbeRuntime"));
        assertTrue(ProbeGuard.isForbidden(null,
                "io/vlinx/profiler/agent/probe/ProbeRuntime"));
        assertTrue(ProbeGuard.isForbidden(ClassLoader.getPlatformClassLoader(),
                "io/vlinx/profiler/agent/probe/ProbeRuntime"));
        assertTrue(ProbeGuard.isProfilerClass("io/vlinx/profiler/boot/BootProbeRuntime"));
        assertFalse(ProbeGuard.isProfilerClass("io/vlinx/other/Thing"));
    }

    @Test
    void detectsPatternsEnteringForbiddenPackages() {
        assertEquals("java", ProbeGuard.conflictOf(ClassMatcher.compile("java.**")));
        assertEquals("java", ProbeGuard.conflictOf(ClassMatcher.compile("java.util.concurrent.**")));
        assertEquals("java", ProbeGuard.conflictOf(ClassMatcher.compile("java.lang.String")));
        assertEquals("com.sun", ProbeGuard.conflictOf(ClassMatcher.compile("com.sun.**")));
        assertEquals("io.vlinx.profiler",
                ProbeGuard.conflictOf(ClassMatcher.compile("io.vlinx.profiler.**")));
    }

    @Test
    void allowsNormalApplicationAndServletPatterns() {
        assertEquals(null, ProbeGuard.conflictOf(ClassMatcher.compile("com.acme.**")));
        assertEquals(null, ProbeGuard.conflictOf(ClassMatcher.compile("com.example.job.*Job")));
        assertEquals(null, ProbeGuard.conflictOf(ClassMatcher.compile("javassist.**")));
        // javax is not blocked at pattern-parse time because javax.servlet is a valid app target;
        // JDK-owned javax classes are filtered out at transform time by the class loader check.
        assertEquals(null, ProbeGuard.conflictOf(ClassMatcher.compile("javax.servlet.**")));
        assertEquals(null, ProbeGuard.conflictOf(ClassMatcher.compile("javax.naming.**")));
    }

    @Test
    void rejectsJavaWildcardCustomProbeDefinition() {
        ProbeRegistry registry = ProbeRegistry.createDefault();
        int before = registry.enabledProbes().size();
        List<CustomProbe> probes = CustomProbeLoader.load(null,
                "danger:java.**:hashCode", registry);
        assertTrue(probes.isEmpty(), "Pattern targeting java.** must not be registered");
        assertEquals(before, registry.enabledProbes().size());

        // Valid custom probe definitions still load normally.
        List<CustomProbe> ok = CustomProbeLoader.load(null,
                "acme:com.acme.rpc.**:invoke:arg0.getMethodName()", registry);
        assertEquals(1, ok.size());
        assertEquals(before + 1, registry.enabledProbes().size());
    }

    @Test
    void rejectsCustomProbeCollidingWithBuiltInProbeName() {
        ProbeRegistry registry = ProbeRegistry.createDefault();
        List<CustomProbe> probes = CustomProbeLoader.load(null, "jdbc:com.acme.**:invoke",
                registry);
        assertTrue(probes.isEmpty(), "Probe names uniquely identify snapshot sections and must not collide");
    }
}
