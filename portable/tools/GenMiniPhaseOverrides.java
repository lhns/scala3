// Build-time-only tool (run on a real JVM, never shipped). Generates the table from which the Scala.js and
// Scala Native builds answer what upstream finds by reflection, which they lack:
//   - for every subclass of dotty.tools.dotc.transform.MegaPhase$MiniPhase in the compiled compiler, which of
//     MiniPhase's prepareFor*/transform* methods it declares (MegaPhase.defines);
//   - the constructor parameter names of the classes in dotc.ast.Trees, which -Wunused looks up by name.
// The JVM build reflects at run time, as upstream does.
//
// Usage: GenMiniPhaseOverrides <scan-classpath> <extra-classpath>... <output-.scala-path>
// Only the first classpath is scanned for MiniPhase subclasses; the others just resolve classes.
// Each <classpath> is split on the platform's own File.pathSeparator (":" on
// Linux/macOS, ";" on Windows) -- taken as multiple args, not pre-joined by
// the caller, so the caller never has to guess which separator a given
// classpath string already uses (a naive caller-side join with a hardcoded
// ":" would shatter "C:\..." Windows paths at their drive-letter colon).
import java.io.File;
import java.io.PrintWriter;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

public class GenMiniPhaseOverrides {

  static final String MINI_PHASE = "dotty.tools.dotc.transform.MegaPhase$MiniPhase";

  static final String TREE_CLASS_PREFIX = "dotty.tools.dotc.ast.Trees$";

  static void collectClassNamesFromDir(File root, File dir, List<String> out) {
    File[] children = dir.listFiles();
    if (children == null) return;
    for (File c : children) {
      if (c.isDirectory()) {
        collectClassNamesFromDir(root, c, out);
      } else if (c.getName().endsWith(".class") && !c.getName().equals("module-info.class")) {
        String rel = root.toURI().relativize(c.toURI()).getPath();
        out.add(rel.substring(0, rel.length() - ".class".length()).replace('/', '.'));
      }
    }
  }

  public static void main(String[] args) throws Exception {
    if (args.length < 2) {
      System.err.println("usage: GenMiniPhaseOverrides <classpath>... <out.scala>");
      System.exit(1);
    }
    File outFile = new File(args[args.length - 1]);

    List<URL> urls = new ArrayList<>();
    List<String> classNames = new ArrayList<>();
    for (int i = 0; i < args.length - 1; i++) {
      boolean scan = i == 0;
      for (String p : args[i].split(File.pathSeparator)) {
        if (p.isEmpty()) continue;
        File f = new File(p);
        if (!f.exists()) continue;
        if (f.isDirectory()) {
          // A compiled-classes directory, such as compilerJVM's: walk it for .class files as
          // the jar branch below walks jar entries.
          urls.add(f.toURI().toURL());
          if (scan) collectClassNamesFromDir(f, f, classNames);
          continue;
        }
        if (!p.endsWith(".jar")) continue;
        urls.add(f.toURI().toURL());
        if (!scan) continue;
        try (JarFile jar = new JarFile(f)) {
          Enumeration<JarEntry> entries = jar.entries();
          while (entries.hasMoreElements()) {
            JarEntry e = entries.nextElement();
            String name = e.getName();
            if (!name.endsWith(".class")) continue;
            if (name.equals("module-info.class") || name.endsWith("/module-info.class")) continue;
            classNames.add(name.substring(0, name.length() - ".class".length()).replace('/', '.'));
          }
        }
      }
    }

    URLClassLoader loader = new URLClassLoader(urls.toArray(new URL[0]), ClassLoader.getSystemClassLoader());
    Class<?> miniPhaseClass;
    try {
      miniPhaseClass = Class.forName(MINI_PHASE, false, loader);
    } catch (ClassNotFoundException ex) {
      System.err.println("could not load " + MINI_PHASE + " from the given classpath -- is scala3-compiler_3 really on it?");
      throw ex;
    }

    // the hooks MegaPhase.defines can ask for
    Set<String> hookNames = new HashSet<>();
    for (Method m : miniPhaseClass.getDeclaredMethods()) {
      if (m.getName().startsWith("prepareFor") || m.getName().startsWith("transform")) hookNames.add(m.getName());
    }

    TreeMap<String, Set<String>> table = new TreeMap<>();
    TreeMap<String, List<String>> treeParameters = new TreeMap<>();
    int skipped = 0;
    for (String className : classNames) {
      Class<?> cls;
      try {
        cls = Class.forName(className, false, loader);
      } catch (Throwable ex) {
        // Best-effort: some classfiles on the classpath won't link outside a
        // real compiler run (missing optional deps, etc). Any MiniPhase
        // subclass genuinely missed here fails loudly and specifically at
        // MegaPhase.defines' runtime lookup (see MegaPhase.scala), not
        // silently -- so skipping unlinkable classes here is safe.
        skipped++;
        continue;
      }
      // Trees' direct member classes, looked up as upstream's HostCompat does at run time
      if (className.startsWith(TREE_CLASS_PREFIX)
          && className.indexOf('$', TREE_CLASS_PREFIX.length()) < 0
          && cls.getConstructors().length > 0) {
        List<String> parameters = new ArrayList<>();
        for (java.lang.reflect.Parameter p : cls.getConstructors()[0].getParameters()) parameters.add(p.getName());
        treeParameters.put(className, parameters);
      }
      if (cls == miniPhaseClass) continue;
      if (!miniPhaseClass.isAssignableFrom(cls)) continue;

      Set<String> names = new HashSet<>();
      for (Method m : cls.getDeclaredMethods()) {
        if (hookNames.contains(m.getName())) names.add(m.getName());
      }
      table.put(cls.getName(), names);
    }

    System.err.println("GenMiniPhaseOverrides: found " + table.size() + " MiniPhase subclasses ("
        + skipped + " classpath entries skipped as unlinkable/irrelevant)");
    if (table.isEmpty()) {
      throw new IllegalStateException("found zero MiniPhase subclasses -- classpath is almost certainly wrong");
    }
    if (treeParameters.isEmpty()) {
      throw new IllegalStateException("found no " + TREE_CLASS_PREFIX + "* classes");
    }

    outFile.getParentFile().mkdirs();
    try (PrintWriter w = new PrintWriter(outFile, "UTF-8")) {
      w.println("// GENERATED by portable/tools/GenMiniPhaseOverrides.java (sbt genMiniPhaseOverrides).");
      w.println("// Do not edit by hand. Read by the HostCompat of Scala.js and Scala Native.");
      w.println("package dotty.tools.dotc.transform");
      w.println();
      w.println("object MiniPhaseOverrides {");
      w.println("  val declaredMethodNames: Map[String, Set[String]] = Map(");
      boolean first = true;
      for (java.util.Map.Entry<String, Set<String>> e : table.entrySet()) {
        StringBuilder sb = new StringBuilder();
        sb.append(first ? "    " : ",\n    ");
        first = false;
        sb.append('"').append(e.getKey()).append("\" -> Set(");
        boolean firstName = true;
        List<String> sorted = new ArrayList<>(e.getValue());
        java.util.Collections.sort(sorted);
        for (String n : sorted) {
          if (!firstName) sb.append(", ");
          firstName = false;
          sb.append('"').append(n).append('"');
        }
        sb.append(")");
        w.print(sb);
      }
      w.println();
      w.println("  )");
      w.println("  val constructorParameterNames: Map[String, List[String]] = Map(");
      List<String> entries = new ArrayList<>();
      for (java.util.Map.Entry<String, List<String>> e : treeParameters.entrySet()) {
        List<String> quoted = new ArrayList<>();
        for (String n : e.getValue()) quoted.add('"' + n + '"');
        // `$` is literal in a plain Scala string
        entries.add("    \"" + e.getKey() + "\" -> List(" + String.join(", ", quoted) + ")");
      }
      w.println(String.join(",\n", entries));
      w.println("  )");
      w.println("}");
    }
    System.err.println("OK: " + outFile);
  }
}
