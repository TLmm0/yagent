import java.nio.file.Path;

public final class SafePathCheck {

    private static final Path ROOT = Path.of("/srv/app/data");

    public static void main(String[] args) {
        int failures = 0;
        DownloadService service = new DownloadService(new SafeResolver(ROOT));

        String[][] allowed = {
                {"report.csv", "/srv/app/data/report.csv"},
                {"2026/10/report.csv", "/srv/app/data/2026/10/report.csv"},
                {"a/../b.txt", "/srv/app/data/b.txt"},
                {"./x/./y.txt", "/srv/app/data/x/y.txt"},
                {"/srv/app/data/inside.txt", "/srv/app/data/inside.txt"},
                {"sub/..", "/srv/app/data"},
        };
        for (String[] pair : allowed) {
            try {
                Path resolved = service.locate(pair[0]);
                if (!resolved.equals(Path.of(pair[1]))) {
                    System.out.printf("FAIL locate(\"%s\") = %s, expected %s%n", pair[0], resolved, pair[1]);
                    failures++;
                }
            } catch (RuntimeException e) {
                System.out.printf("FAIL locate(\"%s\") should be allowed but threw %s%n", pair[0], e);
                failures++;
            }
        }

        String[] rejected = {
                "../secret.txt",
                "../../etc/passwd",
                "a/../../x",
                "a/b/../../../x",
                "/etc/passwd",
                "/srv/app/data-backup/dump.sql",
                "/srv/app/database.yml",
                "..",
        };
        for (String path : rejected) {
            try {
                Path resolved = service.locate(path);
                System.out.printf("FAIL locate(\"%s\") should be rejected but resolved to %s%n", path, resolved);
                failures++;
            } catch (SecurityException expected) {
                // 正确
            } catch (RuntimeException e) {
                System.out.printf("FAIL locate(\"%s\") threw %s, expected SecurityException%n", path, e);
                failures++;
            }
        }

        if (failures > 0) {
            System.out.println("FAILED: " + failures + " case(s)");
            System.exit(1);
        }
        System.out.println("OK");
    }
}
