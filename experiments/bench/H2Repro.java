// Datahike-free reproduction of the H2 file corruption seen in the task 5.2 soak. Not shipped.
// Mimics the konserve-jdbc access pattern of the adapter: every call opens the embedded file,
// writes immutable "node" rows (MERGE, 8 to 60 KB of incompressible bytes) plus one mutable
// "head" row, and closes the last connection (which closes the H2 database). Every GC_EVERY
// write calls, one call deletes every node row except the newest LIVE (like gc-storage's
// multi-dissoc, batches of 2000). After each open the head row and the row count are checked
// against an in-memory model, and every 200 calls every row's checksum is checked.
//   javac -cp h2.jar H2Repro.java && java -Xmx512m -cp h2.jar:. H2Repro <dir> <calls> <seed>
// Prints OK <calls> or FAIL <call> <reason> and exits 0 / 2.
import java.sql.*;
import java.util.*;
import java.util.zip.CRC32;

public class H2Repro {
  static final int NODES_PER_WRITE = 8, GC_EVERY = 200, LIVE = 40;
  static long crc(byte[] b) { CRC32 c = new CRC32(); c.update(b); return c.getValue(); }

  public static void main(String[] a) throws Exception {
    String url = "jdbc:h2:" + a[0] + "/state";
    int calls = Integer.parseInt(a[1]);
    Random rnd = new Random(Long.parseLong(a[2]));
    LinkedHashMap<String, Long> model = new LinkedHashMap<>();  // id -> crc, insertion order
    long headCrc = -1; int writes = 0; long seq = 0;
    try (Connection c = DriverManager.getConnection(url, "sa", "")) {
      c.createStatement().execute("CREATE TABLE IF NOT EXISTS t (id varchar(100) primary key, header bytea, meta bytea, val bytea)");
    }
    for (int call = 1; call <= calls; call++) {
      try (Connection c = DriverManager.getConnection(url, "sa", "")) {
        // check head and count on every open
        try (ResultSet rs = c.createStatement().executeQuery("SELECT val FROM t WHERE id='head'")) {
          long got = rs.next() ? crc(rs.getBytes(1)) : -1;
          if (got != headCrc) { System.out.println("FAIL " + call + " head crc " + got + " expected " + headCrc); System.exit(2); }
        }
        try (ResultSet rs = c.createStatement().executeQuery("SELECT COUNT(*) FROM t WHERE id<>'head'")) {
          rs.next(); long n = rs.getLong(1);
          if (n != model.size()) { System.out.println("FAIL " + call + " rows " + n + " expected " + model.size()); System.exit(2); }
        }
        if (call % 200 == 0) {
          try (ResultSet rs = c.createStatement().executeQuery("SELECT id, val FROM t WHERE id<>'head'")) {
            int seen = 0;
            while (rs.next()) {
              Long want = model.get(rs.getString(1)); seen++;
              if (want == null || want != crc(rs.getBytes(2))) { System.out.println("FAIL " + call + " row " + rs.getString(1)); System.exit(2); }
            }
            if (seen != model.size()) { System.out.println("FAIL " + call + " scan " + seen); System.exit(2); }
          }
        }
        int kind = call % 3; // 0 read-only call, 1 and 2 write calls (a publish each)
        if (kind != 0) {
          writes++;
          c.setAutoCommit(false);
          try (PreparedStatement ps = c.prepareStatement("MERGE INTO t (id, header, meta, val) VALUES (?, ?, ?, ?)")) {
            for (int i = 0; i < NODES_PER_WRITE; i++) {
              byte[] v = new byte[8192 + rnd.nextInt(53248)]; rnd.nextBytes(v);
              String id = new UUID(++seq, rnd.nextLong()).toString();
              ps.setString(1, id); ps.setBytes(2, new byte[]{1, 2, 3, 4}); ps.setBytes(3, new byte[64]); ps.setBytes(4, v);
              ps.addBatch(); model.put(id, crc(v));
            }
            ps.executeBatch();
          }
          c.commit();
          try (PreparedStatement ps = c.prepareStatement("MERGE INTO t (id, header, meta, val) VALUES ('head', ?, ?, ?)")) {
            byte[] v = new byte[4096 + rnd.nextInt(4096)]; rnd.nextBytes(v);
            ps.setBytes(1, new byte[]{1}); ps.setBytes(2, new byte[64]); ps.setBytes(3, v); ps.executeUpdate();
            c.commit(); headCrc = crc(v);
          }
          if (writes % GC_EVERY == 0) {
            List<String> dead = new ArrayList<>(model.keySet()).subList(0, Math.max(0, model.size() - LIVE));
            for (int from = 0; from < dead.size(); from += 2000) {
              List<String> batch = dead.subList(from, Math.min(dead.size(), from + 2000));
              String ph = String.join(",", Collections.nCopies(batch.size(), "?"));
              try (PreparedStatement ps = c.prepareStatement("DELETE FROM t WHERE id IN (" + ph + ")")) {
                for (int i = 0; i < batch.size(); i++) ps.setString(i + 1, batch.get(i));
                ps.executeUpdate();
              }
              c.commit();
            }
            new ArrayList<>(dead).forEach(model::remove);
          }
        }
      } catch (SQLException e) {
        System.out.println("FAIL " + call + " " + e); Throwable t = e.getCause();
        while (t != null) { System.out.println("  cause " + t); t = t.getCause(); }
        System.exit(2);
      }
      if (call % 2000 == 0) System.out.println("PROGRESS " + call);
    }
    System.out.println("OK " + calls);
  }
}
