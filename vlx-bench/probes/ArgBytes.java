// Inspect the exact characters Java sees for command-line arguments and system properties.
//
// Paired with optbytes_agent.c: in the same invocation, the native agent prints the raw
// bytes received in Agent_OnLoad while this class prints the Unicode code points decoded
// in main. Comparing both sides shows whether non-ASCII launcher arguments were corrupted
// at the native boundary or during Java string decoding.
//
// Usage:
//   java -Dvlx.probe=<non-ascii> -cp . ArgBytes <non-ascii>
public class ArgBytes {
    private static String codePoints(String s) {
        StringBuilder sb = new StringBuilder();
        s.codePoints().forEach(cp -> sb.append(String.format(" U+%04X", cp)));
        return sb.toString();
    }

    public static void main(String[] args) {
        for (String key : new String[] {"sun.jnu.encoding", "native.encoding", "file.encoding",
                                        "stdout.encoding"}) {
            System.out.println(key + "=" + System.getProperty(key));
        }
        String prop = System.getProperty("vlx.probe");
        System.out.println("-Dvlx.probe code points:" + (prop == null ? " (unset)" : codePoints(prop)));
        for (int i = 0; i < args.length; i++) {
            System.out.println("args[" + i + "] code points:" + codePoints(args[i]));
        }
    }
}
