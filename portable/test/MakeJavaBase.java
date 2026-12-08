// Usage: java MakeJavaBase.java <java.base.jmod> <out.jar>
// Rebuilds java.base's classes (the jmod's classes/ entries) as a jar that is byte-identical wherever it is built:
// entries sorted by name, stored (no compression: deflate output can differ between zlib builds), fixed timestamp,
// no extra fields. A jmod is a 4-byte header "JM\1\0" followed by a zip.
import java.io.*;
import java.nio.file.*;
import java.time.LocalDateTime;
import java.util.*;
import java.util.zip.*;

public class MakeJavaBase {
  public static void main(String[] a) throws Exception {
    byte[] jmod = Files.readAllBytes(Path.of(a[0]));
    if (jmod[0] != 'J' || jmod[1] != 'M') throw new IOException("not a jmod: " + a[0]);
    TreeMap<String, byte[]> classes = new TreeMap<>();
    try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(jmod, 4, jmod.length - 4))) {
      for (ZipEntry e; (e = in.getNextEntry()) != null; )
        if (!e.isDirectory() && e.getName().startsWith("classes/"))
          classes.put(e.getName().substring("classes/".length()), in.readAllBytes());
    }
    try (ZipOutputStream out = new ZipOutputStream(new BufferedOutputStream(Files.newOutputStream(Path.of(a[1]))))) {
      out.setMethod(ZipOutputStream.STORED);
      for (var c : classes.entrySet()) {
        ZipEntry e = new ZipEntry(c.getKey());
        CRC32 crc = new CRC32(); crc.update(c.getValue());
        e.setMethod(ZipEntry.STORED); e.setSize(c.getValue().length); e.setCompressedSize(c.getValue().length); e.setCrc(crc.getValue());
        e.setTimeLocal(LocalDateTime.of(2000, 1, 1, 0, 0));
        out.putNextEntry(e); out.write(c.getValue()); out.closeEntry();
      }
    }
  }
}
