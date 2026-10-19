import java.util.ArrayList;
import java.util.List;
import java.util.Random;

public final class VersionCheck {

    public static void main(String[] args) {
        int failures = 0;
        String[][] ordered = {
                {"1.9.3", "1.10.0"}, {"1.2.9", "1.2.10"}, {"0.9.0", "0.10.0"}, {"9.0.0", "10.0.0"},
                {"2.0.0", "2.0.1"}, {"1.99.99", "2.0.0"}, {"0.0.9", "0.0.10"}, {"3.4.5", "3.5.0"}
        };
        for (String[] pair : ordered) {
            int cmp = Version.parse(pair[0]).compareTo(Version.parse(pair[1]));
            int reverse = Version.parse(pair[1]).compareTo(Version.parse(pair[0]));
            if (cmp >= 0 || reverse <= 0) {
                System.out.printf("FAIL expected %s < %s, compareTo gave %d / %d%n", pair[0], pair[1], cmp, reverse);
                failures++;
            }
        }
        if (Version.parse("1.2.3").compareTo(Version.parse(" 1.2.3 ")) != 0) {
            System.out.println("FAIL equal versions must compare as 0");
            failures++;
        }

        Random random = new Random(11L);
        for (int i = 0; i < 500; i++) {
            int[] a = {random.nextInt(15), random.nextInt(15), random.nextInt(15)};
            int[] b = {random.nextInt(15), random.nextInt(15), random.nextInt(15)};
            int expected = Integer.signum(compare(a, b));
            int actual = Integer.signum(Version.parse(a[0] + "." + a[1] + "." + a[2])
                    .compareTo(Version.parse(b[0] + "." + b[1] + "." + b[2])));
            if (expected != actual) {
                if (failures < 8) {
                    System.out.printf("FAIL compare %d.%d.%d vs %d.%d.%d gave %d, expected %d%n",
                            a[0], a[1], a[2], b[0], b[1], b[2], actual, expected);
                }
                failures++;
            }
        }

        List<String> releases = new ArrayList<>(List.of("1.8.0", "1.9.3", "1.10.0", "1.10.2", "1.2.0"));
        if (!UpdateChecker.latest(releases).toString().equals("1.10.2")) {
            System.out.println("FAIL latest(...) = " + UpdateChecker.latest(releases) + ", expected 1.10.2");
            failures++;
        }
        if (!UpdateChecker.needsUpdate("1.9.3", releases) || UpdateChecker.needsUpdate("1.10.2", releases)) {
            System.out.println("FAIL needsUpdate is wrong for 1.9.3 / 1.10.2");
            failures++;
        }

        if (failures > 0) {
            System.out.println("FAILED: " + failures + " case(s)");
            System.exit(1);
        }
        System.out.println("OK");
    }

    private static int compare(int[] a, int[] b) {
        for (int i = 0; i < 3; i++) {
            if (a[i] != b[i]) {
                return Integer.compare(a[i], b[i]);
            }
        }
        return 0;
    }
}
