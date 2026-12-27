import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.List;

/**
 * ClassLoader leak demo: simulates repeated hot deployments by creating a new
 * {@code ClassLoader} per generation and deliberately pinning every old loader.
 *
 * <p>Models the classic servlet-container leak where a single dangling reference
 * to an old {@code ClassLoader} (such as an uncleared {@code ThreadLocal}, a
 * running timer thread, or a globally registered JDBC driver) pins every loaded
 * class and all of its static fields on the heap. Here {@link #LEAKED} acts as
 * that pinning root.
 *
 * <p>Each loader defines a generated class with a large static {@code byte[]} so
 * its retained size is substantial. Bytecode is assembled directly without any
 * external library dependency.
 *
 * <p>Usage:
 * <pre>
 *   java -agentpath:dist/libvlxagent.dylib=heap=true,... -cp classes ClassLoaderLeakApp [generations]
 * </pre>
 */
public class ClassLoaderLeakApp {

    /** Number of simulated hot deployments (one fresh ClassLoader each). */
    public static final int GENERATIONS = 12;

    /** Static byte array size held by the class defined in each generation. */
    public static final int STATIC_BYTES = 512 * 1024;

    /** Static root pinning every old loader and class (models a ThreadLocal or global registry). */
    private static final List<Object> LEAKED = new ArrayList<>();

    public static void main(String[] args) throws Exception {
        int generations = args.length > 0 ? Integer.parseInt(args[0]) : GENERATIONS;

        long touched = 0;
        for (int i = 0; i < generations; i++) {
            LeakyLoader loader = new LeakyLoader();
            Class<?> loaded = loader.defineHolder(STATIC_BYTES);
            // Trigger <clinit> so the large static byte[] is actually allocated.
            touched += ((byte[]) loaded.getField("DATA").get(null)).length;
            // Pin both the loader and its loaded class (pinning the class alone would also pin the loader).
            LEAKED.add(loader);
            LEAKED.add(loaded);
        }

        // Force GC so surviving loaders represent genuine leaks rather than uncollected garbage.
        System.gc();

        System.out.printf("Done: created %d leaked ClassLoaders, each defining a class with %d static bytes "
                        + "(total touched=%d bytes)%n",
                generations, STATIC_BYTES, touched);
    }

    /** Minimal ClassLoader subclass creating a distinct loader instance per generation. */
    private static final class LeakyLoader extends URLClassLoader {

        LeakyLoader() {
            super(new URL[0], ClassLoaderLeakApp.class.getClassLoader());
        }

        Class<?> defineHolder(int bytes) throws Exception {
            byte[] code = holderBytecode(bytes);
            return defineClass("vlx.gen.Holder", code, 0, code.length);
        }
    }

    /**
     * Generates bytecode for {@code public class vlx.gen.Holder { public static byte[] DATA; }}
     * with a static initializer setting {@code DATA = new byte[bytes]}.
     *
     * <p>Hand-assembled to keep the demo free of bytecode-generation dependencies.
     */
    private static byte[] holderBytecode(int bytes) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        java.io.DataOutputStream d = new java.io.DataOutputStream(out);
        d.writeInt(0xCAFEBABE);
        d.writeShort(0);            // minor
        d.writeShort(52);           // major: Java 8, universally accepted across JVMs

        // Constant pool: 1 Utf8 vlx/gen/Holder, 2 Class#1, 3 Utf8 java/lang/Object, 4 Class#3,
        // 5 Utf8 DATA, 6 Utf8 [B, 7 Utf8 <clinit>, 8 Utf8 ()V, 9 Utf8 Code,
        // 10 NameAndType#5:#6, 11 Fieldref#2.#10
        d.writeShort(12);
        writeUtf8(d, "vlx/gen/Holder");
        d.writeByte(7); d.writeShort(1);
        writeUtf8(d, "java/lang/Object");
        d.writeByte(7); d.writeShort(3);
        writeUtf8(d, "DATA");
        writeUtf8(d, "[B");
        writeUtf8(d, "<clinit>");
        writeUtf8(d, "()V");
        writeUtf8(d, "Code");
        d.writeByte(12); d.writeShort(5); d.writeShort(6);   // NameAndType
        d.writeByte(9); d.writeShort(2); d.writeShort(10);   // Fieldref

        d.writeShort(0x0021);       // public super
        d.writeShort(2);            // this
        d.writeShort(4);            // super
        d.writeShort(0);            // interfaces

        d.writeShort(1);            // fields
        d.writeShort(0x0009);       // public static
        d.writeShort(5);            // name DATA
        d.writeShort(6);            // descriptor [B
        d.writeShort(0);            // attributes

        d.writeShort(1);            // methods
        d.writeShort(0x0008);       // static
        d.writeShort(7);            // <clinit>
        d.writeShort(8);            // ()V
        d.writeShort(1);            // attributes
        d.writeShort(9);            // Code
        // Static initializer body. Compute array length via (1 << shift) instead of adding
        // an Integer constant pool entry, since STATIC_BYTES is a power of two.
        java.io.ByteArrayOutputStream body = new java.io.ByteArrayOutputStream();
        java.io.DataOutputStream b = new java.io.DataOutputStream(body);
        int shift = Integer.numberOfTrailingZeros(bytes);
        b.writeByte(0x04);                  // iconst_1
        b.writeByte(0x10); b.writeByte(shift);  // bipush shift
        b.writeByte(0x78);                  // ishl
        b.writeByte(0xBC); b.writeByte(8);  // newarray byte
        b.writeByte(0xB3); b.writeShort(11);// putstatic DATA
        b.writeByte(0xB1);                  // return
        byte[] instructions = body.toByteArray();

        d.writeInt(2 + 2 + 4 + instructions.length + 2 + 2);
        d.writeShort(2);            // maxStack
        d.writeShort(0);            // maxLocals
        d.writeInt(instructions.length);
        d.write(instructions);
        d.writeShort(0);            // exception table
        d.writeShort(0);            // attributes

        d.writeShort(0);            // class attributes
        d.flush();
        return out.toByteArray();
    }

    private static void writeUtf8(java.io.DataOutputStream d, String value) throws Exception {
        d.writeByte(1);
        d.writeUTF(value);
    }
}
