package com.paicli.tool;

import org.junit.jupiter.api.Test;

import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * ToolRegistry 是主 Agent 和子 Agent 共享的单例，它上面的 currentProvider/currentModel
 * 由每个 Agent 构造时写入、后写覆盖先写。子 Agent 允许用自己的模型之后，
 * 那两个字段就不再代表"此刻正在跑的是谁"，得靠这里的线程作用域绑定。
 */
class ModelContextTest {

    /**
     * 没有绑定时返回 null，调用方据此回退到 ToolRegistry 上的字段。
     */
    @Test
    void currentIsNullWithoutBinding() {
        assertNull(ModelContext.current());
    }

    /**
     * 绑定生效、离开作用域还原，并且 provider/model 都规范化成小写 trim。
     */
    @Test
    void bindingAppliesAndRestores() {
        try (ModelContext.Scope ignored = ModelContext.bind("  STEP ", " Step-3.7-Flash ")) {
            ModelContext.Binding binding = ModelContext.current();
            assertEquals("step", binding.provider());
            assertEquals("step-3.7-flash", binding.model());
        }
        assertNull(ModelContext.current(), "离开作用域必须还原，否则会泄漏到下一个任务");
    }

    /**
     * 嵌套绑定还原成外层的值，而不是直接清空 —— 子 Agent 派生子 Agent 时不能把父的绑定抹掉。
     */
    @Test
    void nestedBindingRestoresOuterValue() {
        try (ModelContext.Scope outer = ModelContext.bind("glm", "glm-5.1")) {
            try (ModelContext.Scope inner = ModelContext.bind("deepseek", "deepseek-v4")) {
                assertEquals("deepseek", ModelContext.current().provider());
            }
            assertEquals("glm", ModelContext.current().provider(),
                    "内层结束后应回到外层绑定");
        }
        assertNull(ModelContext.current());
    }

    /**
     * 用 InheritableThreadLocal 是为了让 ToolRegistry.executeTools() 派生的工作线程
     * 继承发起方的模型绑定；否则并行工具执行时绑定会丢。
     */
    @Test
    void bindingIsInheritedByChildThreads() throws Exception {
        try (ModelContext.Scope ignored = ModelContext.bind("kimi", "kimi-k2")) {
            Thread child = new Thread(() ->
                    assertEquals("kimi", ModelContext.current().provider()));
            child.start();
            child.join();
        }
    }

    /**
     * 两个线程各绑各的，互不串台 —— 这正是原来那两个共享字段做不到的事。
     */
    @Test
    void concurrentBindingsDoNotLeakAcrossThreads() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<String> a = pool.submit(() -> {
                try (ModelContext.Scope ignored = ModelContext.bind("glm", "glm-5.1")) {
                    Thread.sleep(30);
                    return ModelContext.current().model();
                }
            });
            Future<String> b = pool.submit(() -> {
                try (ModelContext.Scope ignored = ModelContext.bind("step", "step-3.7-flash")) {
                    Thread.sleep(30);
                    return ModelContext.current().model();
                }
            });
            assertEquals("glm-5.1", a.get());
            assertEquals("step-3.7-flash", b.get());
        } finally {
            pool.shutdownNow();
        }
    }
}
