package com.paicli.skill;

import com.paicli.agent.Agent;
import com.paicli.tool.ToolRegistry;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.function.Consumer;

/** 各入口共用的 Skill 初始化；每个会话有独立的注入缓冲区。 */
public record SkillRuntime(SkillRegistry registry, SkillContextBuffer buffer) {

    public static SkillRuntime load(Path home, Path workspace) {
        return load(home, workspace, message -> LoggerFactory.getLogger(SkillRuntime.class).warn(message));
    }

    // Runtime API 可并发创建会话，避免两个线程同时清理、重建同一个内置缓存。
    public static synchronized SkillRuntime load(Path home, Path workspace, Consumer<String> warning) {
        Path cache = home.resolve(".paicli/skills-cache");
        try {
            new SkillBuiltinExtractor(cache).extractAll();
        } catch (Exception e) {
            warning.accept("内置 skill 解压失败: " + e.getMessage());
        }
        SkillRegistry registry = new SkillRegistry(cache,
                home.resolve(".paicli/skills"), workspace.resolve(".paicli/skills"),
                new SkillStateStore(home.resolve(".paicli/skills.json")));
        registry.reload();
        return new SkillRuntime(registry, new SkillContextBuffer());
    }

    /** 工具写入和 Agent 消费必须使用同一个 buffer，否则只会回显「已加载」。 */
    public void attachTo(Agent agent, ToolRegistry tools) {
        tools.setSkillRegistry(registry);
        tools.setSkillContextBuffer(buffer);
        agent.setSkillRegistry(registry);
        agent.setSkillContextBuffer(buffer);
    }
}
