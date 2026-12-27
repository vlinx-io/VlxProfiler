import java.lang.ref.WeakReference;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import io.vlinx.profiler.agent.probe.ClassLoadingRuntime;
import io.vlinx.profiler.agent.probe.ClassLoadingSupport;

/** Deterministic class-loading fixture: app loader, 12 isolated loaders, and one loader overriding only public loadClass(String). */
public final class ClassLoadingProbeDemo {
    public static void main(String[] args) throws Exception {
        if(args.length==3) {
            System.out.println("PID="+ProcessHandle.current().pid());
            long deadline=System.nanoTime()+30_000_000_000L;
            while(!Files.exists(Path.of(args[2])) && System.nanoTime()<deadline) Thread.sleep(20);
            if(!Files.exists(Path.of(args[2]))) throw new IllegalStateException("attach timeout");
        }
        ClassLoader app=ClassLoadingProbeDemo.class.getClassLoader();
        Class<?> first=Class.forName("e3.fixture.AppLoaded",false,app);
        if(app.loadClass("e3.fixture.AppLoaded")!=first) throw new AssertionError("application cache identity");
        ExecutorService pool=Executors.newFixedThreadPool(4);
        List<Future<WeakReference<ClassLoader>>> work=new ArrayList<>();
        URL url=Path.of(args[0]).toUri().toURL();
        try {
            int baselineLoaders=ClassLoadingRuntime.loaderCount();
            for(int cycle=0;cycle<3;cycle++) {
            work.clear();
            for(int i=0;i<4;i++) work.add(pool.submit(()->{
                URLClassLoader loader=new URLClassLoader(new URL[]{url},null);
                try {
                    Class<?> loaded=loader.loadClass("e3.fixture.Loaded");
                    if(loader.loadClass("e3.fixture.Loaded")!=loaded) throw new AssertionError("isolated cache identity");
                    try { loader.loadClass("e3.fixture.Missing"); throw new AssertionError("expected CNFE"); }
                    catch(ClassNotFoundException expected) { }
                    return new WeakReference<ClassLoader>(loader);
                } finally { loader.close(); }
            }));
            List<WeakReference<ClassLoader>> refs=new ArrayList<>();
            for(Future<WeakReference<ClassLoader>> f:work) refs.add(f.get());
            long deadline=System.nanoTime()+5_000_000_000L;
            int live;
            do {
                System.gc(); Thread.sleep(20); live=0;
                for(WeakReference<ClassLoader> ref:refs) if(ref.get()!=null) live++;
            } while(live>0 && System.nanoTime()<deadline);
            if(live!=0) throw new AssertionError("loaders retained="+live);
            if(ClassLoadingRuntime.loaderCount()>baselineLoaders) throw new AssertionError("loader identity table grew after collection");
            }
            WeakReference<ClassLoader> publicOnly=exercisePublicOnly(url);
            long publicDeadline=System.nanoTime()+5_000_000_000L;
            while(publicOnly.get()!=null && System.nanoTime()<publicDeadline) {System.gc();Thread.sleep(20);}
            if(publicOnly.get()!=null) throw new AssertionError("public-only loader retained");
            exerciseShadowName(url);
            if(ClassLoadingRuntime.loaderCount()>baselineLoaders) throw new AssertionError("public-only identity table grew");
            if(!ClassLoadingRuntime.isRecording()) throw new AssertionError("recording unavailable");
            int before=ClassLoadingRuntime.query(0,1000,"e3.fixture.",-1).size();
            ClassLoadingSupport.configure(false,10_000,"e3.fixture.");
            app.loadClass("e3.fixture.AppLoaded");
            if(ClassLoadingRuntime.query(0,1000,"e3.fixture.",-1).size()!=before) throw new AssertionError("recorded while off");
            ClassLoadingSupport.configure(true,10_000,"e3.fixture."); app.loadClass("e3.fixture.AppLoaded");
            System.out.println("CHECK classload cycles=3 loaders=12 collected=12 failed=12 publicOnly=3 publicCollected=1 stopped=verified transformed="+ClassLoadingSupport.transformed()+" failures="+ClassLoadingSupport.failures());
        } finally { pool.shutdownNow(); }
    }
    private static WeakReference<ClassLoader> exercisePublicOnly(URL url) throws Exception {
        PublicOnlyLoader loader=new PublicOnlyLoader(url);
        try {
            Class<?> loaded=loader.loadClass("e3.fixture.PublicLoaded");
            if(loader.loadClass("e3.fixture.PublicLoaded")!=loaded) throw new AssertionError("public-only cache identity");
            try {loader.loadClass("e3.fixture.PublicMissing");throw new AssertionError("expected public-only CNFE");}
            catch(ClassNotFoundException expected) { }
            return new WeakReference<>(loader);
        } finally {loader.close();}
    }
    private static void exerciseShadowName(URL url) throws Exception {
        try(URLClassLoader loader=new URLClassLoader(new URL[]{url},null)) {
            Class<?> shadow=loader.loadClass("ClassLoadingProbeDemo$PublicOnlyLoader");
            if(ClassLoader.class.isAssignableFrom(shadow))throw new AssertionError("shadow fixture is a loader");
            Object result=shadow.getMethod("loadClass",String.class).invoke(shadow.getConstructor().newInstance(),"shadow");
            if(result!=String.class)throw new AssertionError("shadow business method changed");
        }
    }
    /** Calls findClass directly without delegating to loadClass(String, boolean), covering the public-only entry point. */
    public static final class PublicOnlyLoader extends URLClassLoader {
        PublicOnlyLoader(URL url) {super(new URL[]{url},null);}
        @Override public Class<?> loadClass(String name) throws ClassNotFoundException {
            if(!name.startsWith("e3.fixture.Public")) return super.loadClass(name);
            synchronized(getClassLoadingLock(name)) {
                Class<?> value=findLoadedClass(name);
                return value==null?findClass(name):value;
            }
        }
    }
}
