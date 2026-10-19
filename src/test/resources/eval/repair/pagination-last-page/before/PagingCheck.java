import java.util.ArrayList;
import java.util.List;

public final class PagingCheck {

    public static void main(String[] args) {
        int failures = 0;
        for (int size = 0; size <= 40; size++) {
            List<Integer> items = new ArrayList<>();
            for (int i = 0; i < size; i++) {
                items.add(i);
            }
            for (int pageSize = 1; pageSize <= 12; pageSize++) {
                Paginator<Integer> paginator = new Paginator<>(items, pageSize);
                int expectedPages = (size + pageSize - 1) / pageSize;
                if (paginator.totalPages() != expectedPages) {
                    if (failures < 5) {
                        System.out.printf("FAIL totalPages(size=%d, pageSize=%d) = %d, expected %d%n",
                                size, pageSize, paginator.totalPages(), expectedPages);
                    }
                    failures++;
                    continue;
                }
                List<Integer> seen = new ArrayList<>();
                for (int n = 1; n <= expectedPages; n++) {
                    Page<Integer> page = paginator.page(n);
                    seen.addAll(page.items());
                    if (page.hasNext() != (n < expectedPages)) {
                        System.out.printf("FAIL hasNext of page %d/%d (size=%d) = %s%n",
                                n, expectedPages, size, page.hasNext());
                        failures++;
                    }
                }
                if (!seen.equals(items)) {
                    if (failures < 5) {
                        System.out.printf("FAIL walking all pages (size=%d, pageSize=%d) gave %s%n",
                                size, pageSize, seen);
                    }
                    failures++;
                }
                if (!paginator.page(expectedPages + 1).items().isEmpty() || !paginator.page(0).items().isEmpty()) {
                    System.out.println("FAIL out-of-range page must be empty");
                    failures++;
                }
            }
        }
        if (failures > 0) {
            System.out.println("FAILED: " + failures + " case(s)");
            System.exit(1);
        }
        System.out.println("OK");
    }
}
