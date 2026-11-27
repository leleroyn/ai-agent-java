package com.jtzj.agent.runtime;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * {@link DenyListCommandValidator} 的拆段语义：引号与转义内的 {@code ; | &} 不算分隔符。
 *
 * <p>回归 2026-11-27 线上事故：白名单 {@code ips,python3} 时，模型写
 * {@code python3 -c "import requests; print(requests.post(''http://…/getNextWorkDay'', …))"}
 * 被拆成两段，第二段的 token 取到 basename {@code getNextWorkDay\'} 而判「不在白名单」，
 * 模型连拒十次后回答「由于安全限制，我无法通过 shell 命令执行 Python 代码发送 HTTP 请求」。
 */
class DenyListCommandValidatorTest {

    private static final Set<String> IPS_PY = Set.of("ips", "python3");

    private final DenyListCommandValidator withBlacklist =
            new DenyListCommandValidator(List.of("curl", "wget", "/opt/agent-cli/native/ips"));
    private final DenyListCommandValidator noBlacklist =
            new DenyListCommandValidator(List.of());

    @Test
    void semicolonInsideDoubleQuotesIsNotASeparator() {
        String command = "python3 -c \"import requests;"
                + " print(requests.post(\'http://192.168.2.203:8088/resource/getNextWorkDay\',"
                + " json={\'date\':\'1622771734725\',\'addDay\':\'-2\'}).text)\"";
        assertTrue(withBlacklist.validate(command, IPS_PY).isAllowed());
    }

    @Test
    void semicolonInsideSingleQuotesIsNotASeparator() {
        assertTrue(withBlacklist.validate("python3 -c \'import os; print(1)\'", IPS_PY).isAllowed());
    }

    @Test
    void newlineInsideQuotesIsNotASeparator() {
        assertTrue(withBlacklist.validate("python3 -c \"print(1);\nprint(2)\"", IPS_PY).isAllowed());
    }

    @Test
    void pipeSegmentsAreAllChecked() {
        Set<String> withGrep = Set.of("ips", "python3", "grep");
        assertTrue(withBlacklist.validate("ips seal src/a.jpg | grep result", withGrep).isAllowed());
        assertFalse(withBlacklist.validate("ips seal src/a.jpg | grep result", IPS_PY).isAllowed());
        assertFalse(withBlacklist.validate("ips seal src/a.jpg | cat out.txt", IPS_PY).isAllowed());
    }

    @Test
    void chainedCommandsAreChecked() {
        assertFalse(withBlacklist.validate("ips seal src/a.jpg; rm -rf /", IPS_PY).isAllowed());
    }

    @Test
    void escapedSeparatorDoesNotSplit() {
        assertTrue(withBlacklist.validate("python3 a.py\\;b ips seal src/a.jpg", IPS_PY).isAllowed());
    }

    @Test
    void blacklistMatchesFirstTokenOfEverySegment() {
        assertFalse(withBlacklist.validate("curl http://192.168.2.203:8088/x", IPS_PY).isAllowed());
        assertFalse(withBlacklist.validate("/usr/bin/curl -s http://x", IPS_PY).isAllowed());
        assertFalse(withBlacklist.validate("echo a | wget http://x", IPS_PY).isAllowed());
    }

    @Test
    void blacklistPathSuffixBlocksTheUnwrappedBinary() {
        assertFalse(withBlacklist.validate("/opt/agent-cli/native/ips seal src/a.jpg", Set.of("ips"))
                .isAllowed());
        assertTrue(noBlacklist.validate("/opt/agent-cli/native/ips seal src/a.jpg", Set.of("ips"))
                .isAllowed());
    }

    @Test
    void relativePathEscapingCurrentDirectoryIsRejected() {
        Set<String> withParse = Set.of("ips", "python3", "parse");
        assertFalse(withBlacklist.validate("./../../etc/passwd", withParse).isAllowed());
        assertTrue(withBlacklist.validate("./parse.py src/a.txt", withParse).isAllowed());
    }
}
