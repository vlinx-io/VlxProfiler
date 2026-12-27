package io.vlinx.profiler.agent.probe;

import io.vlinx.profiler.agent.transform.ProbeTransformer;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.*;
import static org.junit.jupiter.api.Assertions.*;

/** Verifies that stack-map frame resolution does not prematurely load inner delayed-listener classes that still need to be instrumented later. */
class GrpcFrameLoadingTest implements Opcodes {
    private static final String LISTENER="io/grpc/ClientCall$Listener";
    private static final String DELAYED="io/grpc/internal/DelayedClientCall$DelayedListener";
    @Test void delayedListenerRemainsUnloadedDuringParentTransformation() {
        byte[] listener=header(LISTENER,"java/lang/Object");
        byte[] delayed=header(DELAYED,LISTENER);
        int[] definitions={0};
        ClassLoader loader=new ClassLoader(getClass().getClassLoader()) {
            @Override protected Class<?> loadClass(String name,boolean resolve) throws ClassNotFoundException {
                if(name.equals(DELAYED.replace('/','.'))) {definitions[0]++;throw new ClassNotFoundException(name);}
                if(name.equals(LISTENER.replace('/','.'))) {
                    Class<?> type=findLoadedClass(name);
                    return type==null?defineClass(name,listener,0,listener.length):type;
                }
                return super.loadClass(name,resolve);
            }
            @Override public InputStream getResourceAsStream(String name) {
                return name.equals(DELAYED+".class")?new ByteArrayInputStream(delayed):super.getResourceAsStream(name);
            }
        };
        String owner="io/grpc/internal/DelayedClientCall";
        ClassWriter writer=new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(V1_6,ACC_PUBLIC,owner,null,"java/lang/Object",null);
        MethodVisitor method=writer.visitMethod(ACC_PUBLIC,"start","(L"+LISTENER+";Lio/grpc/Metadata;)V",null,null);
        method.visitCode();method.visitVarInsn(ALOAD,1);method.visitVarInsn(ASTORE,3);
        method.visitVarInsn(ALOAD,2);Label merge=new Label();method.visitJumpInsn(IFNULL,merge);
        method.visitTypeInsn(NEW,DELAYED);method.visitInsn(DUP);method.visitVarInsn(ALOAD,1);
        method.visitMethodInsn(INVOKESPECIAL,DELAYED,"<init>","(L"+LISTENER+";)V",false);
        method.visitVarInsn(ASTORE,3);method.visitLabel(merge);method.visitVarInsn(ALOAD,3);
        method.visitMethodInsn(INVOKEVIRTUAL,LISTENER,"onReady","()V",false);
        method.visitInsn(RETURN);method.visitMaxs(0,0);method.visitEnd();writer.visitEnd();
        ProbeRegistry registry=ProbeRegistry.createDefault();registry.enableOnly(new String[]{"grpcclient"});
        byte[] transformed=new ProbeTransformer(registry).transform(loader,owner,null,null,writer.toByteArray());
        assertNotNull(transformed);
        assertEquals(0,definitions[0],"frame resolution defined the listener before its transformer callback");
    }
    private static byte[] header(String name,String parent) {
        ClassWriter writer=new ClassWriter(0);writer.visit(V1_6,ACC_PUBLIC,name,null,parent,null);writer.visitEnd();return writer.toByteArray();
    }
}
