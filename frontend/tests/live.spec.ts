import { expect, test } from '@playwright/test';

const liveBase = process.env.EDA_LIVE_BASE_URL;
const liveToken = process.env.EDA_LIVE_TOKEN;

test.describe('Live Spring Boot + PostgreSQL 17 Console E2E', () => {
  test.skip(!liveBase || !liveToken, 'Set EDA_LIVE_BASE_URL and EDA_LIVE_TOKEN to run live browser E2E');

  test('real browser creates, publishes, executes, inspects lineage & capacity, and disables a platform-v2 pipeline', async ({
    page,
  }) => {
    const unexpectedErrors: string[] = [];
    await page.addInitScript(() => {
      (window as unknown as { __cspViolations: string[] }).__cspViolations = [];
      document.addEventListener('securitypolicyviolation', (ev) => {
        (window as unknown as { __cspViolations: string[] }).__cspViolations.push(
          `${ev.violatedDirective}: ${ev.blockedURI}`,
        );
      });
    });

    page.on('pageerror', (err) => unexpectedErrors.push(`pageerror: ${err.message}`));
    page.on('console', (msg) => {
      if (msg.type() === 'error') {
        unexpectedErrors.push(`console.error: ${msg.text()}`);
      }
    });

    await page.goto(`${liveBase}/console/index.html`);
    await page.fill('#eda-bearer-token', liveToken!);
    await page.click('button[type="submit"]');
    await expect(page.getByRole('heading', { name: '管道配置中心' })).toBeVisible();

    const storage = await page.evaluate(() => ({
      local: window.localStorage.length,
      session: window.sessionStorage.length,
      cookies: document.cookie,
    }));
    expect(storage).toEqual({ local: 0, session: 0, cookies: '' });

    // Create a brand new pipeline on the live platform-v2 route
    await page.click('button:has-text("新建管道")');
    await page.fill('#pipeline-title', 'Live PG E2E 管道');
    await page.fill('#pipeline-desc', '真实浏览器 + Spring Boot + PostgreSQL 17 全链路实测');
    await page.click('button:has-text("创建草稿")');
    await expect(page.locator('.alert-ok')).toContainText('Live PG E2E 管道');

    // Publish and execute against real PostgreSQL + ReferenceFileTargetV2
    await page.click('button:has-text("发布 v1")');
    await expect(page.locator('.alert-ok')).toContainText('已发布生效版本 v2');

    await page.click('button:has-text("立即运行")');
    await expect(page.locator('.alert-ok')).toContainText('FINISHED');

    // Inspect local ledger lineage and capacity from real PostgreSQL
    await page.click('button:has-text("查血缘")');
    await expect(page.locator('.json-box')).toContainText('VERIFIED_LOCAL_LEDGER');
    await page.click('button:has-text("刷新容量与待处理任务")');
    await expect(page.locator('.meta-item-label:has-text("活跃请求")')).toBeVisible();

    // Disable with inline confirmation and log out
    await page.getByRole('button', { name: '停用', exact: true }).click();
    await page.getByRole('button', { name: '确认停用', exact: true }).click();
    await expect(page.locator('.alert-ok')).toContainText('已停用');

    await page.click('button:has-text("退出并清除令牌")');
    await expect(page.locator('#eda-bearer-token')).toBeVisible();

    const cspViolations = await page.evaluate(
      () => (window as unknown as { __cspViolations: string[] }).__cspViolations,
    );
    expect(cspViolations).toEqual([]);
    expect(unexpectedErrors).toEqual([]);
  });
});
