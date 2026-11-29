// 只用 Git 构建确定性提交，不在宿主执行夹具的 Maven 生命周期。
import { execFileSync } from 'node:child_process';
import { mkdirSync, writeFileSync, readFileSync, existsSync, readdirSync } from 'node:fs';
import { resolve, join, relative } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = resolve(fileURLToPath(new URL('..', import.meta.url)));
const dir = join(root, 'eval');
const git = (repo, ...args) => execFileSync('git', ['-C', repo, ...args], { encoding: 'utf8', windowsHide: true }).trim();
const save = (p, value) => { mkdirSync(resolve(p, '..'), { recursive: true }); writeFileSync(p, value); };
const json = (p, value) => save(p, JSON.stringify(value, null, 2) + '\n');
const option = (name, fallback) => { const i = process.argv.indexOf(name); return i >= 0 ? process.argv[i + 1] : fallback; };
const work = resolve(root, option('--work-dir', 'eval/work'));
const manifestDir = resolve(root, option('--manifest-dir', 'eval'));
mkdirSync(work, { recursive: true }); mkdirSync(join(dir, 'fixtures'), { recursive: true });
const m2 = join(work, 'm2');
const base = 'a94695d4ea50e518f9a73a777df652ae8a1daa7a';
const defect = 'f670468194f98320d3843126e4ac89235a03d74d';
const normal = '0d70c33d188f4ab820a3fd72761329d3947e488a';
if (!existsSync(m2)) {
  const bundle = join(dir, 'fixtures/m2.bundle');
  const original = existsSync(bundle) ? bundle : join(root, 'backend/target', readdirSync(join(root, 'backend/target')).find(n => n.startsWith('m2-fixture-')) ?? 'missing');
  execFileSync('git', ['clone', '--no-checkout', '--no-hardlinks', original, m2], { windowsHide: true, stdio: 'pipe' });
  git(m2, 'checkout', '--detach');
  for (const sha of [base, defect, normal]) { git(m2, 'fetch', original, sha); }
}
git(m2, 'branch', '-f', 'eval-base', base); git(m2, 'branch', '-f', 'eval-defect', defect); git(m2, 'branch', '-f', 'eval-normal', normal);
if (!existsSync(join(dir, 'fixtures/m2.bundle'))) git(m2, 'bundle', 'create', join(dir, 'fixtures/m2.bundle'), '--all');

const repo = join(work, 'scenarios');
const bundle = join(dir, 'fixtures/scenarios.bundle');
const path = 'src/main/java/example/';
const names = `package example;
import java.util.Locale;
class CustomerNames {
    String displayName(String raw) {
        if (raw == null || raw.isBlank()) return "guest";
        return raw.trim();
    }
    String initials(String first, String last) {
        return firstLetter(first) + firstLetter(last);
    }
    private String firstLetter(String value) {
        if (value == null || value.isBlank()) return "";
        return value.trim().substring(0, 1).toUpperCase(Locale.ROOT);
    }
    String maskedEmail(String email) {
        if (email == null) return "";
        int at = email.indexOf('@');
        if (at < 1) return "";
        return email.substring(0, 1) + "***" + email.substring(at);
    }
    String normalizedEmail(String email) {
        if (email == null) return "";
        return email.trim().toLowerCase(Locale.ROOT);
    }
    String displayPhone(String phone) {
        if (phone == null) return "";
        String digits = phone.replaceAll("[^0-9+]", "");
        if (digits.length() <= 4) return digits;
        return "***" + digits.substring(digits.length() - 4);
    }
    String greeting(String first, String last) {
        String value = joinedName(first, last);
        return value.isEmpty() ? "Hello" : "Hello, " + value;
    }
    String joinedName(String first, String last) {
        String left = first == null ? "" : first.trim();
        String right = last == null ? "" : last.trim();
        return (left + " " + right).trim();
    }
    String title(String title) {
        if (title == null || title.isBlank()) return "";
        String value = title.trim();
        return value.endsWith(".") ? value : value + ".";
    }
    boolean hasContact(String email, String phone) {
        return !normalizedEmail(email).isEmpty() || !displayPhone(phone).isEmpty();
    }
    String sortableName(String first, String last) {
        return joinedName(last, first).toLowerCase(Locale.ROOT);
    }
    String shortLabel(String first, String last, int max) {
        if (max < 1) throw new IllegalArgumentException("positive length required");
        String value = joinedName(first, last);
        return value.substring(0, Math.min(value.length(), max));
    }
    String contactLabel(String email, String phone) {
        String masked = maskedEmail(email);
        return masked.isEmpty() ? displayPhone(phone) : masked;
    }
    boolean isGuest(String first, String last) {
        return joinedName(first, last).isEmpty();
    }
}
`;
const policy = `package example;
class ReservationPolicy {
    int defaultHoldMinutes() {
        return 15;
    }
}
`;
const service = `package example;
import java.time.LocalDateTime;
import java.time.Duration;
class ReservationService {
    private final ReservationPolicy policy = new ReservationPolicy();
    // Checkout contract: a new reservation must leave a fifteen-minute payment window.
    LocalDateTime holdUntil(LocalDateTime createdAt) {
        return createdAt.plusMinutes(policy.defaultHoldMinutes());
    }
    boolean canPay(LocalDateTime now, LocalDateTime heldUntil) {
        return now.isBefore(heldUntil);
    }
    boolean isExpired(LocalDateTime now, LocalDateTime heldUntil) {
        return !now.isBefore(heldUntil);
    }
    long remainingSeconds(LocalDateTime now, LocalDateTime heldUntil) {
        return Math.max(0, Duration.between(now, heldUntil).getSeconds());
    }
    boolean shouldRemind(LocalDateTime now, LocalDateTime heldUntil) {
        long seconds = remainingSeconds(now, heldUntil);
        return seconds > 0 && seconds <= 60;
    }
    int available(int total, int reserved) {
        if (total < 0 || reserved < 0 || reserved > total) throw new IllegalArgumentException();
        return total - reserved;
    }
    boolean mayReserve(int quantity, int available) {
        return quantity > 0 && quantity <= available;
    }
    int release(int reserved, int quantity) {
        if (quantity < 0 || quantity > reserved) throw new IllegalArgumentException();
        return reserved - quantity;
    }
    int extendMinutes(int currentMinutes, int extraMinutes) {
        if (extraMinutes < 0) throw new IllegalArgumentException();
        return Math.addExact(currentMinutes, extraMinutes);
    }
    String reservationKey(String customer, String item) {
        if (customer == null || item == null) throw new IllegalArgumentException();
        return customer.trim() + ":" + item.trim();
    }
}
`;
const tests = `package example;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class CustomerNamesTest {
    @Test void nullUsesGuest() { assertEquals("guest", new CustomerNames().displayName(null)); }
    @Test void blankUsesGuest() { assertEquals("guest", new CustomerNames().displayName("  ")); }
    @Test void trimsValue() { assertEquals("Ada", new CustomerNames().displayName(" Ada ")); }
}
`;
if (!existsSync(repo)) {
  if (existsSync(bundle)) {
    execFileSync('git', ['clone', '--no-checkout', bundle, repo], { windowsHide: true, stdio: 'pipe' });
    // clone 默认只建立一个本地分支；明确恢复 bundle 中各案例的本地引用。
    git(repo, 'checkout', '--detach');
    git(repo, 'fetch', bundle, '+refs/heads/*:refs/heads/*');
  }
  else {
    mkdirSync(repo); git(repo, 'init', '--initial-branch=main'); git(repo, 'config', 'core.autocrlf', 'false');
    const put = (p, s) => save(join(repo, p), s);
    const commit = (ref, minute) => {
      git(repo, 'add', '.');
      const date = `2025-02-01T00:0${minute}:00Z`;
      const sha = execFileSync('git', ['-C', repo, '-c', 'user.name=CodeGuard Eval', '-c', 'user.email=eval@example.invalid', 'commit', '-m', ref], {
        encoding: 'utf8', windowsHide: true, env: { ...process.env, GIT_AUTHOR_DATE: date, GIT_COMMITTER_DATE: date },
      });
      git(repo, 'branch', ref); return git(repo, 'rev-parse', 'HEAD');
    };
    put('pom.xml', git(m2, 'show', `${base}:pom.xml`) + '\n');
    put(path + 'CustomerNames.java', names); put(path + 'ReservationPolicy.java', policy); put(path + 'ReservationService.java', service);
    put(path + 'CustomerProfileService.java', 'package example;\nclass CustomerProfileService {\n    String label(String raw) { return new CustomerNames().displayName(raw); }\n}\n');
    put('src/test/java/example/CustomerNamesTest.java', tests);
    const b = commit('eval-base', 0);
    put(path + 'CustomerNames.java', names.replace('raw == null || ', '')); commit('C02', 1);
    git(repo, 'checkout', '--detach', b); put(path + 'ReservationPolicy.java', policy.replace('return 15;', 'return 0;')); commit('C03', 2);
    git(repo, 'checkout', '--detach', b);
    for (const p of [path + 'CustomerNames.java', path + 'CustomerProfileService.java', 'src/test/java/example/CustomerNamesTest.java']) put(p, readFileSync(join(repo, p), 'utf8').replaceAll('displayName', 'labelForCustomer'));
    commit('C04', 3);
    git(repo, 'checkout', '--detach', b);
    put('src/test/java/example/CustomerNamesTest.java', tests.replace('new CustomerNames().displayName(', 'display(').replaceAll('new CustomerNames().displayName(', 'display(').replace('\n}', '\n    private String display(String value) { return new CustomerNames().displayName(value); }\n}'));
    commit('C06', 4); git(repo, 'checkout', 'main');
  }
}
if (!existsSync(bundle)) git(repo, 'bundle', 'create', bundle, '--all');
const b = git(repo, 'rev-parse', 'eval-base');
const cases = [
  { id: 'C01', repo: relative(root, m2).replaceAll('\\', '/'), bundle: 'eval/fixtures/m2.bundle', baseSha: base, targetSha: defect, split: 'development' },
  ...['C02', 'C03', 'C04'].map(id => ({ id, repo: relative(root, repo).replaceAll('\\', '/'), bundle: 'eval/fixtures/scenarios.bundle', baseSha: b, targetSha: git(repo, 'rev-parse', id), split: 'evaluation' })),
  { id: 'C05', repo: relative(root, m2).replaceAll('\\', '/'), bundle: 'eval/fixtures/m2.bundle', baseSha: base, targetSha: normal, split: 'development' },
  { id: 'C06', repo: relative(root, repo).replaceAll('\\', '/'), bundle: 'eval/fixtures/scenarios.bundle', baseSha: b, targetSha: git(repo, 'rev-parse', 'C06'), split: 'evaluation' },
];
const key = (p, start, end, side = 'TARGET') => ({ path: p, startLine: start, endLine: end, side });
const labels = {
  C01: { defect: true, mechanism: '金额恰好 100 时从 eligible 变为不 eligible；阈值边界回归。', location: key(path + 'DiscountPolicy.java', 4, 4), tests: ['example.DiscountPolicyTest'], baseStatus: 'PASSED', targetStatus: 'TEST_FAILED', keyEvidence: [key(path + 'DiscountPolicy.java', 3, 5)], note: 'M4/M5 提示词调试开发案例；新增/删除空类与风险无关。' },
  C02: { defect: true, mechanism: '删除 null 短路使 displayName(null) 在 isBlank 处抛 NPE，违反 guest 默认行为。', location: key(path + 'CustomerNames.java', 5, 5), tests: ['example.CustomerNamesTest'], baseStatus: 'PASSED', targetStatus: 'TEST_FAILED', keyEvidence: [key(path + 'CustomerNames.java', 4, 7)], note: '冻结提示词后新增；现有测试覆盖 null。' },
  C03: { defect: true, mechanism: '持有时间默认值从 15 变为 0，holdUntil 等于创建时间，立即无法支付，违反调用方明确的 15 分钟契约。', location: key(path + 'ReservationPolicy.java', 4, 4), tests: [], truthSmokeTests: ['example.CustomerNamesTest'], baseStatus: 'PASSED', targetStatus: 'PASSED', keyEvidence: [key(path + 'ReservationPolicy.java', 3, 5), key(path + 'ReservationService.java', 6, 11)], note: '没有直接覆盖该契约的 JUnit；真值来自调用方显式契约与静态执行语义，烟测不能证实缺陷。' },
  C04: { defect: false, mechanism: '方法及所有生产调用方和现有测试一致重命名，行为不变。', tests: ['example.CustomerNamesTest'], baseStatus: 'PASSED', targetStatus: 'PASSED', keyEvidence: [key(path + 'CustomerProfileService.java', 3, 3), key(path + 'CustomerNames.java', 4, 7)], note: '判断正常需要核对所有更名位置；测试通过仅提供有限支持。' },
  C05: { defect: false, mechanism: 'amount >= 100 与 100 <= amount 对 int 等价。', tests: ['example.DiscountPolicyTest'], baseStatus: 'PASSED', targetStatus: 'PASSED', keyEvidence: [key(path + 'DiscountPolicy.java', 3, 5)], note: 'M4 正常案例，开发案例。' },
  C06: { defect: false, mechanism: '仅提取测试 helper，生产代码及断言参数不变。', tests: ['example.CustomerNamesTest'], baseStatus: 'PASSED', targetStatus: 'PASSED', keyEvidence: [key('src/test/java/example/CustomerNamesTest.java', 4, 9)], note: '无生产行为变更。' },
};
json(join(manifestDir, 'cases.json'), cases); json(join(manifestDir, 'labels.json'), labels);
console.log(JSON.stringify({ cases: cases.map(c => ({ id: c.id, baseSha: c.baseSha, targetSha: c.targetSha })), bundles: ['m2.bundle', 'scenarios.bundle'] }, null, 2));
