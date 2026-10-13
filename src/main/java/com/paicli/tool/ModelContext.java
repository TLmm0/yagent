package com.paicli.tool;

import java.util.Locale;

/**
 * 当前正在执行的 provider / model 绑定。
 *
 * <p>{@link ToolRegistry} 是主 Agent 和子 Agent 共享的单例，它上面的 {@code currentProvider} /
 * {@code currentModel} 字段由每个 Agent 构造时写入，后写的会盖掉先写的。只要所有 Agent
 * 用同一个模型就没问题，但一旦子 Agent 允许指定自己的模型（{@code spawn_agent}），
 * 那两个字段就不再能代表"此刻正在跑的是谁"。</p>
 *
 * <p>这里提供一个线程作用域的覆盖：子 Agent 执行期间 {@link #bind} 自己的模型，
 * 结束时还原；ToolRegistry 优先读作用域绑定，没有绑定才回退到字段。写法与
 * {@code com.paicli.runtime.CancellationContext} 保持一致（InheritableThreadLocal，
 * 使 {@code ToolRegistry.executeTools()} 派生的工作线程能继承）。</p>
 */
public final class ModelContext {

    /** 一次绑定的 provider / model，两个字段都已规范化为小写 trim 后的值。 */
    public record Binding(String provider, String model) {
        public Binding {
            provider = normalize(provider);
            model = normalize(model);
        }
    }

    /** 解除绑定的句柄，配合 try-with-resources 使用。 */
    public interface Scope extends AutoCloseable {
        @Override
        void close();
    }

    private static final InheritableThreadLocal<Binding> LOCAL = new InheritableThreadLocal<>();

    private ModelContext() {
    }

    /**
     * 在当前线程（及其之后派生的线程）上绑定 provider / model，直到 {@link Scope#close()}。
     * 支持嵌套：close 时还原为绑定前的值而不是直接清空。
     */
    public static Scope bind(String provider, String model) {
        Binding previous = LOCAL.get();
        LOCAL.set(new Binding(provider, model));
        return () -> {
            if (previous == null) {
                LOCAL.remove();
            } else {
                LOCAL.set(previous);
            }
        };
    }

    /** 当前线程的绑定；没有绑定返回 null，调用方应回退到 ToolRegistry 上的字段。 */
    public static Binding current() {
        return LOCAL.get();
    }

    private static String normalize(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }
}
