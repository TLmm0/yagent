import java.util.ArrayList;
import java.util.List;
import java.util.Random;

public final class MergeCheck {

    public static void main(String[] args) {
        int failures = 0;
        failures += expect(List.of(new Interval(1, 10), new Interval(2, 3), new Interval(4, 5)),
                List.of(new Interval(1, 10)));
        failures += expect(List.of(new Interval(5, 6), new Interval(1, 3), new Interval(3, 4)),
                List.of(new Interval(1, 4), new Interval(5, 6)));
        failures += expect(List.of(), List.of());

        Random random = new Random(99L);
        for (int round = 0; round < 500; round++) {
            List<Interval> input = new ArrayList<>();
            int n = 1 + random.nextInt(8);
            for (int i = 0; i < n; i++) {
                int start = random.nextInt(60);
                input.add(new Interval(start, start + random.nextInt(25)));
            }
            List<Interval> expected = reference(input);
            List<Interval> actual = IntervalMerger.merge(input);
            if (!actual.equals(expected)) {
                if (failures < 5) {
                    System.out.printf("FAIL merge(%s) = %s, expected %s%n", input, actual, expected);
                }
                failures++;
            }
        }

        Calendar calendar = new Calendar().add(540, 600).add(550, 560).add(570, 630).add(700, 720);
        if (calendar.busyMinutes() != 110) {
            System.out.println("FAIL busyMinutes = " + calendar.busyMinutes() + ", expected 110");
            failures++;
        }

        if (failures > 0) {
            System.out.println("FAILED: " + failures + " case(s)");
            System.exit(1);
        }
        System.out.println("OK");
    }

    private static int expect(List<Interval> input, List<Interval> expected) {
        List<Interval> actual = IntervalMerger.merge(input);
        if (!actual.equals(expected)) {
            System.out.printf("FAIL merge(%s) = %s, expected %s%n", input, actual, expected);
            return 1;
        }
        return 0;
    }

    /** 逐分钟涂色的笨办法，作参照。 */
    private static List<Interval> reference(List<Interval> input) {
        boolean[] covered = new boolean[200];
        boolean[] point = new boolean[200];
        for (Interval interval : input) {
            point[interval.start()] = true;
            for (int t = interval.start(); t < interval.end(); t++) {
                covered[t] = true;
            }
        }
        List<Interval> result = new ArrayList<>();
        int t = 0;
        while (t < 200) {
            if (covered[t]) {
                int start = t;
                while (t < 200 && covered[t]) {
                    t++;
                }
                result.add(new Interval(start, t));
            } else if (point[t]) {
                result.add(new Interval(t, t));
                t++;
            } else {
                t++;
            }
        }
        // 端点相接的也要合并：[a,b] 和 [b,c] 合成 [a,c]；零长度区间若落在别的区间端点上同样并入
        List<Interval> joined = new ArrayList<>();
        for (Interval interval : result) {
            if (!joined.isEmpty() && interval.start() <= joined.get(joined.size() - 1).end()) {
                Interval last = joined.remove(joined.size() - 1);
                joined.add(new Interval(last.start(), Math.max(last.end(), interval.end())));
            } else {
                joined.add(interval);
            }
        }
        return joined;
    }
}
