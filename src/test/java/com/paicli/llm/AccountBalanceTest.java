package com.paicli.llm;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 余额查询的分档语义。
 *
 * <p>这里守的是一条产品判断：<b>「没有接口」和「查询失败」必须是两种结果</b>。
 * 合并成一个会让 Anthropic 用户每次敲 /balance 都看到红色失败，以为是自己 key 配错了。</p>
 */
class AccountBalanceTest {

    /** 没有公开接口是常态，不是错误——不能渲染成失败。 */
    @Test
    void unsupportedIsNotAnError() {
        AccountBalance balance = AccountBalance.unsupported("anthropic");
        assertEquals(AccountBalance.Kind.UNSUPPORTED, balance.kind());
        assertFalse(balance.available());
        assertTrue(balance.summary().contains("anthropic"),
                "提示里要带 provider 名，否则用户不知道是哪家不支持");
    }

    /** 查询失败和不支持要分得开。 */
    @Test
    void errorIsDistinctFromUnsupported() {
        AccountBalance error = AccountBalance.error("deepseek", "HTTP 401");
        assertEquals(AccountBalance.Kind.ERROR, error.kind());
        assertFalse(error.available());
        assertTrue(error.summary().contains("401"));
    }

    /**
     * 配额不能被当成金额。套餐制 provider 根本没有「余额」这个量，
     * 把它说成金额是对用户撒谎。
     */
    @Test
    void quotaAndAmountAreSeparateKinds() {
        AccountBalance quota = AccountBalance.quota("glm", "配额剩余 120/200", "");
        AccountBalance amount = AccountBalance.amount("deepseek", "12.34 CNY", "");

        assertEquals(AccountBalance.Kind.QUOTA, quota.kind());
        assertEquals(AccountBalance.Kind.AMOUNT, amount.kind());
        assertTrue(quota.available());
        assertTrue(amount.available(), "两者都算查到了，只是口径不同");
    }

    /** null 字段要被规范成空串，免得渲染出字面量 "null"。 */
    @Test
    void nullFieldsAreNormalized() {
        AccountBalance balance = new AccountBalance(null, AccountBalance.Kind.ERROR, null, null);
        assertEquals("", balance.provider());
        assertEquals("", balance.summary());
        assertEquals("", balance.detail());
    }

    /**
     * 没覆写 queryBalance 的 provider 必须默认「不支持」，而不是抛异常或返回 null。
     * 交互主循环里一个 NPE 就能把会话打断。
     */
    @Test
    void clientsWithoutOverrideDefaultToUnsupported() {
        LlmClient bare = new LlmClient() {
            @Override
            public ChatResponse chat(List<Message> messages, List<Tool> tools) {
                throw new UnsupportedOperationException();
            }

            @Override
            public ChatResponse chat(List<Message> messages, List<Tool> tools, StreamListener listener) {
                throw new UnsupportedOperationException();
            }

            @Override
            public String getModelName() {
                return "fake-model";
            }

            @Override
            public String getProviderName() {
                return "fake";
            }
        };

        AccountBalance balance = bare.queryBalance();
        assertEquals(AccountBalance.Kind.UNSUPPORTED, balance.kind());
        assertEquals("fake", balance.provider());
    }

    /** 大数字要折成万/亿，19,100,301 直接打出来没人读得出还剩多少。 */
    @Test
    void tokenCountsAreFoldedForReadability() {
        assertEquals("1910.0万", GLMClient.formatTokens(19_100_301L));
        assertEquals("2000.0万", GLMClient.formatTokens(20_000_000L));
        assertEquals("1.20亿", GLMClient.formatTokens(120_000_000L));
        assertEquals("9999", GLMClient.formatTokens(9_999L), "不到一万就原样显示");
    }
}
