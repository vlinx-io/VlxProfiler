package io.vlinx.profiler.idea;

import com.intellij.openapi.application.ReadAction;
import com.intellij.openapi.project.Project;
import com.intellij.pom.Navigatable;
import com.intellij.psi.JavaPsiFacade;
import com.intellij.psi.PsiClass;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiMethod;
import com.intellij.psi.search.GlobalSearchScope;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * Navigates from a Hot Spots table row to its source declaration.
 *
 * <p>Navigation jumps to the <b>method declaration line</b>. Hot Spots are aggregated per method:
 * samples for a single method may land on many different lines, so a Hot Spots row represents the
 * entire method rather than a single line. To inspect line-level breakdown within a method, use the
 * Call Tree and Flame Graph in the web UI.
 */
public final class VlxSourceNavigator {

    private VlxSourceNavigator() {
    }

    /**
     * Navigates to the method declaration. Returns {@code null} on success, or a diagnostic
     * message explaining why navigation could not be completed.
     *
     * <p>Must be called on the EDT because {@code navigate} opens an editor.
     */
    public static @Nullable String jump(@NotNull Project project, @NotNull HotSpotRow row) {
        String className = row.className();
        String methodName = row.methodName();
        if (className == null || methodName == null) {
            return "Could not parse method name: " + row.method();
        }

        // Snapshot class names use JVM binary notation ($ for inner classes); PSI expects dotted names.
        String fqn = className.replace('$', '.');
        // Use computeBlocking instead of compute: compute is deprecated in 2026.1 and flagged
        // by JetBrains Plugin Verifier (./gradlew verifyPlugin).
        Navigatable target = ReadAction.computeBlocking(() -> resolve(project, fqn, methodName));
        if (target == null) {
            return "Class " + className + " was not found in this project. "
                    + "It likely belongs to the JDK or a dependency without attached sources.";
        }
        target.navigate(true);
        return null;
    }

    private static @Nullable Navigatable resolve(Project project, String fqn, String methodName) {
        PsiClass cls = JavaPsiFacade.getInstance(project)
                .findClass(fqn, GlobalSearchScope.allScope(project));
        if (cls == null) {
            return null;
        }
        PsiElement target = pickMember(cls, methodName);
        return target instanceof Navigatable navigatable ? navigatable : null;
    }

    /**
     * Selects the target member inside the resolved class.
     *
     * <p>{@code <init>} is a constructor and {@code <clinit>} is a static initializer; neither is
     * a regular method name. When no exact member is found, fall back to the class itself so the
     * file still opens instead of doing nothing.
     */
    private static PsiElement pickMember(PsiClass cls, String methodName) {
        if ("<init>".equals(methodName)) {
            PsiMethod[] constructors = cls.getConstructors();
            return constructors.length > 0 ? constructors[0] : cls;
        }
        if ("<clinit>".equals(methodName)) {
            return cls;
        }
        // checkBases=true so inherited methods listed in Hot Spots are resolved as well.
        PsiMethod[] methods = cls.findMethodsByName(methodName, true);
        return methods.length > 0 ? methods[0] : cls;
    }
}
