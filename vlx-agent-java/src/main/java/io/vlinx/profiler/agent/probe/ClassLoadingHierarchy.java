package io.vlinx.profiler.agent.probe;

import java.util.HashSet;
import java.util.Set;

/** Type index isolated by weak class loader identity; stores only class names without retaining loaders or Class objects. */
public final class ClassLoadingHierarchy {
    private final BoundedWeakIdentityMap<Set<String>> scopes=new BoundedWeakIdentityMap<>(20_000);
    private final Set<String> bootstrap=new HashSet<>();
    private int entries;
    public synchronized boolean remember(ClassLoader loader,String name) {
        if(name==null || name.length()>4096)return false;
        Set<String> names=loader==null?bootstrap:scopes.get(loader);
        if(names!=null && names.contains(name))return true;
        if(entries>=20_000)return false;
        if(names==null) {names=new HashSet<>();if(!scopes.put(loader,names))return false;}
        names.add(name);entries++;return true;
    }
    public synchronized boolean parentKnown(ClassLoader loader,String name) {
        // java.* classes cannot be defined by application class loaders; other same-named classes cannot be inferred from parent records.
        if(name!=null && name.startsWith("java/") && bootstrap.contains(name))return true;
        Set<String> names=loader==null?bootstrap:scopes.get(loader);
        return names!=null && names.contains(name);
    }
}
