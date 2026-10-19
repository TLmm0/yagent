import java.util.List;

/**
 * 把一个列表切成固定大小的页。页码从 1 开始。
 * 最后一页可以不满；列表为空时总页数是 0。
 */
public final class Paginator<T> {

    private final List<T> items;
    private final int pageSize;

    public Paginator(List<T> items, int pageSize) {
        if (pageSize <= 0) {
            throw new IllegalArgumentException("pageSize must be positive");
        }
        this.items = List.copyOf(items);
        this.pageSize = pageSize;
    }

    public int totalPages() {
        // 向上取整：最后一页不满也要算一页
        return (items.size() + pageSize - 1) / pageSize;
    }

    /** 页码越界时返回空页，不抛异常。 */
    public Page<T> page(int number) {
        if (number < 1 || number > totalPages()) {
            return new Page<>(number, List.of(), false);
        }
        int from = (number - 1) * pageSize;
        int to = Math.min(from + pageSize, items.size());
        return new Page<>(number, items.subList(from, to), number < totalPages());
    }
}
