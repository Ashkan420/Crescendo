package crescendo.test;

import java.io.File;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Runs every compiled test class under the directory named by {@code crescendo.test.dir}: a
 * class whose file name ends in {@code Test.class}, declaring
 * {@code public static void main(String[] args)}. No registration list - a test that exists
 * runs. Exit 0 only when at least one test ran and none failed; the last line is the summary.
 */
public final class Main {

    private Main() {
    }

    public static void main(String[] args) throws Exception {
        List<String> names = new ArrayList<>();
        collect(new File(System.getProperty("crescendo.test.dir")), "", names);
        int failed = 0;
        for (String name : names) {
            String label = name.substring(name.lastIndexOf('.') + 1);
            try {
                Method main = Class.forName(name).getMethod("main", String[].class);
                if (!Modifier.isStatic(main.getModifiers())) {
                    throw new IllegalStateException("main is not static");
                }
                main.invoke(null, (Object) new String[0]);
                System.out.println("PASS " + label);
            } catch (Throwable problem) {
                failed++;
                Throwable cause = problem instanceof InvocationTargetException && problem.getCause() != null
                        ? problem.getCause() : problem;
                System.out.println("FAIL " + label + " - " + cause);
                cause.printStackTrace(System.out);
            }
        }
        System.out.println("--- tests --- " + (names.size() - failed) + " passed, " + failed
                + " failed, " + names.size() + " total");
        System.exit(failed == 0 && !names.isEmpty() ? 0 : 1);
    }

    /** Class files directly in each package, named like a test; never an inner class. */
    private static void collect(File dir, String prefix, List<String> names) {
        File[] files = dir.listFiles();
        if (files == null) {
            return;
        }
        Arrays.sort(files);
        for (File file : files) {
            if (file.isDirectory()) {
                collect(file, prefix + file.getName() + ".", names);
            } else if (file.getName().endsWith("Test.class")) {
                String name = file.getName();
                names.add(prefix + name.substring(0, name.length() - ".class".length()));
            }
        }
    }
}
