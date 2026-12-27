package io.vlinx.profiler.agent.probe;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/** Bounded event store for actual {@code loadClass} invocations; the loader identity table holds no strong references to application loaders. */
public final class ClassLoadingRuntime {
    public static final int MAX_CAPACITY = 100_000;
    public static final int MAX_DEPTH = 128;
    private static final BoundedWeakIdentityMap<Long> LOADERS = new BoundedWeakIdentityMap<>(20_000);
    private static final AtomicLong LOADER_IDS = new AtomicLong();
    private static final AtomicLong EVENT_IDS = new AtomicLong();
    private static final ThreadLocal<Local> LOCAL = ThreadLocal.withInitial(Local::new);
    private static final Object EVENTS_LOCK = new Object();
    private static volatile boolean recording;
    private static volatile String prefix = "";
    private static volatile long generation = 1;
    private static Event[] events = new Event[10_000];
    private static int count;
    private static long dropped;
    private static long sequence;
    private static final AtomicLong depthDropped = new AtomicLong();
    private static volatile EventSink sink = event -> { };

    public interface EventSink { void record(Event event); }

    public static final class Event {
        public final long id, generation, loaderId, definingLoaderId, parentLoaderId, parentEventId;
        public final long startNanos, durationNanos;
        public final int depth;
        public final String className, outcome, errorType;
        public long sequence;
        Event(long id, long generation, long loaderId, long definingLoaderId, long parentLoaderId,
              long parentEventId, long startNanos, long durationNanos, int depth,
              String className, String outcome, String errorType) {
            this.id=id; this.generation=generation; this.loaderId=loaderId;
            this.definingLoaderId=definingLoaderId; this.parentLoaderId=parentLoaderId;
            this.parentEventId=parentEventId; this.startNanos=startNanos;
            this.durationNanos=durationNanos; this.depth=depth; this.className=className;
            this.outcome=outcome; this.errorType=errorType;
        }
    }

    private static final class Active {
        long id, generation, loaderId, parentLoaderId, start;
        String name;
        boolean cached;
    }
    private static final class Local {
        final Active[] stack = new Active[MAX_DEPTH];
        int depth;
        Local() { for(int i=0;i<stack.length;i++) stack[i]=new Active(); }
    }

    private ClassLoadingRuntime() { }

    /** Defaults and validation live in backend or agent configuration; the UI does not maintain a duplicate capture configuration. */
    public static void configure(boolean on, int capacity, String classPrefix) {
        if (capacity < 1 || capacity > MAX_CAPACITY) throw new IllegalArgumentException("capacity out of range");
        if (classPrefix == null || classPrefix.length() > 512 || classPrefix.indexOf('\n') >= 0
                || classPrefix.indexOf('\r') >= 0) throw new IllegalArgumentException("invalid class prefix");
        synchronized (EVENTS_LOCK) {
            if (events.length != capacity) {
                if (recording || count != 0) throw new IllegalStateException("clear stopped recording before resizing");
                events = new Event[capacity];
            }
            prefix = classPrefix;
            recording = on;
        }
    }
    public static boolean isRecording() { return recording; }
    public static int capacity() { synchronized(EVENTS_LOCK) { return events.length; } }
    public static long generation() { return generation; }
    public static long dropped() { synchronized(EVENTS_LOCK) { return dropped + depthDropped.get(); } }
    public static int loaderCount() { return LOADERS.size(); }
    public static String classPrefix() { return prefix; }
    static void appendTo(io.vlinx.profiler.protocol.ProbeDetailsData data) {
        synchronized(EVENTS_LOCK) {
            data.classGeneration=generation; data.classLastSequence=sequence;
            data.classDropped=dropped+depthDropped.get(); data.classRecording=recording;
            data.classCapacity=events.length; data.classPrefix=prefix;
            for(int i=0;i<count;i++) {
                Event e=events[i];
                data.classLoads.add(new io.vlinx.profiler.protocol.ProbeDetailsData.ClassLoad(e.sequence,e.id,
                        e.loaderId,e.definingLoaderId,e.parentLoaderId,e.parentEventId,e.startNanos,e.durationNanos,
                        e.depth,e.className,e.outcome,e.errorType));
            }
        }
        data.loaderCount=LOADERS.size(); data.loaderOverflow=LOADERS.rejected();
    }
    public static long loaderOverflow() { return LOADERS.rejected(); }
    public static void setSink(EventSink replacement) { sink = replacement == null ? event -> { } : replacement; }
    public static void warmup() { LOCAL.get(); loaderId(ClassLoadingRuntime.class.getClassLoader()); }
    public static void clear() {
        if(recording) throw new IllegalStateException("stop before clear");
        synchronized(EVENTS_LOCK) {
            java.util.Arrays.fill(events,null); count=0; dropped=0; depthDropped.set(0); generation++;
        }
        // Loader IDs are never reused; live loaders keep stable IDs while weak entries are purged automatically.
    }
    public static List<Event> query(long afterId, int limit, String classPrefix, long loaderId) {
        if(afterId<0 || limit<1 || limit>1000 || classPrefix==null || loaderId < -1)
            throw new IllegalArgumentException("invalid query");
        List<Event> result=new ArrayList<>();
        synchronized(EVENTS_LOCK) {
            for(int i=0;i<count && result.size()<limit;i++) {
                Event e=events[i];
                if(e.sequence>afterId && e.className.startsWith(classPrefix) && (loaderId==-1 || e.loaderId==loaderId)) result.add(e);
            }
        }
        return result;
    }

    private static long loaderId(Object loader) {
        if(loader==null) return 0;
        synchronized(LOADERS) {
            Long id=LOADERS.get(loader);
            if(id!=null) return id;
            long next=LOADER_IDS.incrementAndGet();
            return LOADERS.put(loader,next)? next : -1;
        }
    }

    public static long enter(Object loader, String name, boolean cached) {
        if(!recording || name==null || !name.startsWith(prefix)) return 0;
        try {
            Local local=LOCAL.get();
            long id=loaderId(loader);
            if(local.depth>0) {
                Active top=local.stack[local.depth-1];
                if(top.loaderId==id && top.name.equals(name)) return 0; // Skip nested wrapper frames within the same loader
            }
            if(local.depth==MAX_DEPTH) { depthDropped.incrementAndGet(); return 0; }
            Active a=local.stack[local.depth];
            a.id=EVENT_IDS.incrementAndGet(); a.generation=generation; a.loaderId=id;
            a.name=name.length()>4096?name.substring(0,4096):name; a.cached=cached;
            a.parentLoaderId=-1;
            if(loader instanceof ClassLoader) {
                try { a.parentLoaderId=loaderId(((ClassLoader)loader).getParent()); } catch(Throwable ignored) { }
            }
            a.start=System.nanoTime();
            local.depth++;
            return a.id;
        } catch(Throwable ignored) { return 0; }
    }

    public static void exit(long token, Class<?> result, Throwable error) {
        if(token==0) return;
        try {
            Local local=LOCAL.get();
            if(local.depth==0 || local.stack[local.depth-1].id!=token) return;
            long now=System.nanoTime();
            Active a=local.stack[--local.depth];
            long defining=-1;
            if(result!=null) try { defining=loaderId(result.getClassLoader()); } catch(Throwable ignored) { }
            Event event=new Event(a.id,a.generation,a.loaderId,defining,a.parentLoaderId,
                    local.depth==0?0:local.stack[local.depth-1].id,a.start,Math.max(0,now-a.start),local.depth,
                    a.name,error!=null||result==null?"FAILED":a.cached?"CACHE_HIT":"LOADED",
                    error==null?null:error.getClass().getName());
            a.name=null;
            synchronized(EVENTS_LOCK) {
                if(event.generation!=generation) return;
                if(count==events.length) { dropped++; return; }
                event.sequence=++sequence;
                events[count++]=event;
            }
            try { sink.record(event); } catch(Throwable ignored) { }
        } catch(Throwable ignored) { }
    }
}
