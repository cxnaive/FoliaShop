import java.sql.Connection;
import java.sql.Driver;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import java.util.Properties;

/**
 * 离线检查隔离测试服 H2 数据库的轻量工具（仅在停服后运行，通过 classpath 加载 H2 驱动）。
 */
public class H2Tool {
    public static void main(String[] args) throws Exception {
        if (args.length < 3) {
            System.err.println("Usage: H2Tool <dbFileWithoutExt> <query|exec> <sql>");
            System.exit(2);
        }
        String dbPath = args[0];
        String mode = args[1];
        String sql = args[2];
        String url = "jdbc:h2:" + dbPath + ";IFEXISTS=TRUE";

        Driver driver = (Driver) Class.forName("org.h2.Driver")
                .getDeclaredConstructor().newInstance();
        Properties props = new Properties();
        props.setProperty("user", "sa");
        props.setProperty("password", "");

        try (Connection conn = driver.connect(url, props);
             Statement stmt = conn.createStatement()) {
            if ("exec".equalsIgnoreCase(mode)) {
                int updated = stmt.executeUpdate(sql);
                System.out.println("UPDATED=" + updated);
            } else {
                try (ResultSet rs = stmt.executeQuery(sql)) {
                    ResultSetMetaData meta = rs.getMetaData();
                    int cols = meta.getColumnCount();
                    while (rs.next()) {
                        StringBuilder line = new StringBuilder();
                        for (int i = 1; i <= cols; i++) {
                            if (i > 1) line.append('\t');
                            line.append(meta.getColumnLabel(i).toLowerCase())
                                    .append('=')
                                    .append(rs.getString(i));
                        }
                        System.out.println(line);
                    }
                }
            }
        }
    }
}
