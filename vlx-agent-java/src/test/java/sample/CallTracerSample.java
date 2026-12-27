package sample;
public class CallTracerSample {
    public int repeated(int n) { return n+1; }
    public long repeated(long n) { return n+1; }
    public int recursive(int n) { return n==0?1:recursive(n-1)+1; }
    public void exceptional() { try { throw new IllegalArgumentException("expected"); } finally { repeated(7); } }
    public int catches() { try { exceptional(); } catch(IllegalArgumentException expected) { return 3; } finally { repeated(9L); } return 0; }
}
