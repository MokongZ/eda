import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { expect, test } from '@playwright/test';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const distDir = path.resolve(__dirname, '../dist');

const EXACT_CSP =
  "default-src 'none'; script-src 'self'; style-src 'self'; connect-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'";

const STATIC_FILES: Record<string, { file: string; type: string }> = {
  '/console/index.html': { file: 'index.html', type: 'text/html; charset=utf-8' },
  '/console/app.js': { file: 'app.js', type: 'application/javascript; charset=utf-8' },
  '/console/app.css': { file: 'app.css', type: 'text/css; charset=utf-8' },
};

let server: http.Server;
let baseUrl: string;

test.beforeAll(async () => {
  for (const entry of Object.values(STATIC_FILES)) {
    const full = path.join(distDir, entry.file);
    if (!fs.existsSync(full)) {
      throw new Error(`Missing built console asset: ${full}. Run "npm run build" first.`);
    }
  }
  const actualFiles = fs.readdirSync(distDir).sort();
  expect(actualFiles).toEqual(['app.css', 'app.js', 'index.html']);

  server = http.createServer((req, res) => {
    const url = new URL(req.url ?? '/', 'http://127.0.0.1');
    const asset = STATIC_FILES[url.pathname];
    if (!asset || req.method !== 'GET') {
      res.writeHead(404, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ status: 404, message: 'not found' }));
      return;
    }
    const content = fs.readFileSync(path.join(distDir, asset.file));
    res.writeHead(200, {
      'Content-Type': asset.type,
      'Content-Security-Policy': EXACT_CSP,
      'Cache-Control': 'no-store',
      'X-Content-Type-Options': 'nosniff',
      'Referrer-Policy': 'no-referrer',
    });
    res.end(content);
  });

  await new Promise<void>((resolve) => {
    server.listen(0, '127.0.0.1', () => {
      const addr = server.address();
      if (addr && typeof addr === 'object') {
        baseUrl = `http://127.0.0.1:${addr.port}`;
      }
      resolve();
    });
  });
});

test.afterAll(async () => {
  await new Promise<void>((resolve) => server.close(() => resolve()));
});

test('strict CSP, memory-only session, full pipeline lifecycle, idempotent retry, diagnostics and abort-on-logout', async ({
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
      const text = msg.text();
      if (
        text.includes('status of 401 (Unauthorized)') ||
        text.includes('status of 503 (Service Unavailable)')
      ) {
        return;
      }
      unexpectedErrors.push(`console.error: ${text}`);
    }
  });

  const now = '2026-12-31T08:00:00Z';
  const pipelines: Array<{
    id: string;
    route: { engine: string; source: string; scope: string; mode: string; target: string };
    active?: number;
    latest: {
      version: number;
      title: string;
      description: string;
      binding: string;
      action: 'DRAFT' | 'PUBLISHED' | 'DISABLED';
      actor: string;
      createdAt: string;
    };
  }> = [];
  const historyMap = new Map<string, Array<(typeof pipelines)[number]['latest']>>();
  const runsMap = new Map<
    string,
    Array<{
      id: string;
      version: number;
      actor: string;
      createdAt: string;
      result: { nativeId?: string; sequence?: number; state: string };
    }>
  >();

  let failFirstRun = true;
  const seenLaunchIds: string[] = [];
  let holdWorkspaceRequest = false;
  let releaseHeldWorkspace: (() => void) | null = null;

  await page.route('**/api/**', async (route) => {
    const req = route.request();
    const url = new URL(req.url());
    const auth = req.headers()['authorization'];
    if (auth !== 'Bearer valid-stage1-token') {
      await route.fulfill({
        status: 401,
        contentType: 'application/json',
        body: JSON.stringify({ status: 401, code: 'AUTH_REQUIRED', message: 'authentication required' }),
      });
      return;
    }

    if (url.pathname === '/api/control' && req.method() === 'GET') {
      if (holdWorkspaceRequest) {
        await new Promise<void>((resolve) => {
          releaseHeldWorkspace = resolve;
        });
      }
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({
          roles: ['OBSERVER', 'SOURCE_ADMIN', 'INGESTOR', 'OPERATOR'],
          routes: [
            {
              engine: 'platform-v2',
              source: 'managed-source',
              scope: 'inventory',
              mode: 'BATCH',
              target: 'managed-target',
            },
            {
              engine: 'drop',
              source: 'local-drop',
              scope: '*',
              mode: 'DROP',
              target: 'offline-fixture-v1',
            },
          ],
          pipelines,
        }),
      });
      return;
    }

    if (url.pathname === '/api/control/pipelines' && req.method() === 'POST') {
      const body = req.postDataJSON() as {
        route: { engine: string; source: string; scope: string; mode: string; target: string };
        title: string;
        description: string;
        expected: number;
      };
      const id = `11111111-1111-4111-8111-11111111111${pipelines.length + 1}`;
      const rev = {
        version: 1,
        title: body.title,
        description: body.description,
        binding: 'a1b2c3d4e5f607080910111213141516',
        action: 'DRAFT' as const,
        actor: 'stage1-admin',
        createdAt: now,
      };
      const pipeline = { id, route: body.route, latest: rev };
      pipelines.push(pipeline);
      historyMap.set(id, [rev]);
      runsMap.set(id, []);
      await route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(pipeline) });
      return;
    }

    const editMatch = url.pathname.match(/^\/api\/control\/pipelines\/([^/]+)$/);
    if (editMatch && req.method() === 'PUT') {
      const id = editMatch[1];
      const body = req.postDataJSON() as { title: string; description: string; expected: number };
      const p = pipelines.find((x) => x.id === id)!;
      const rev = {
        ...p.latest,
        version: body.expected + 1,
        title: body.title,
        description: body.description,
        action: 'DRAFT' as const,
      };
      p.latest = rev;
      historyMap.get(id)!.unshift(rev);
      await route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(p) });
      return;
    }

    const pubMatch = url.pathname.match(/^\/api\/control\/pipelines\/([^/]+)\/(publish|disable)$/);
    if (pubMatch && req.method() === 'POST') {
      const [, id, op] = pubMatch;
      const expected = Number(url.searchParams.get('expected'));
      const p = pipelines.find((x) => x.id === id)!;
      const next = expected + 1;
      const rev = {
        ...p.latest,
        version: next,
        action: op === 'publish' ? ('PUBLISHED' as const) : ('DISABLED' as const),
      };
      p.latest = rev;
      if (op === 'publish') {
        p.active = next;
      } else {
        delete p.active;
      }
      historyMap.get(id)!.unshift(rev);
      await route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(p) });
      return;
    }

    const histMatch = url.pathname.match(/^\/api\/control\/pipelines\/([^/]+)\/history$/);
    if (histMatch && req.method() === 'GET') {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify(historyMap.get(histMatch[1]) ?? []),
      });
      return;
    }

    const recoverMatch = url.pathname.match(/^\/api\/control\/pipelines\/([^/]+)\/runs\/([^/]+)\/recover$/);
    if (recoverMatch && req.method() === 'POST') {
      const [, id, reqId] = recoverMatch;
      const action = url.searchParams.get('action');
      const list = runsMap.get(id) ?? [];
      const found = list.find((r) => r.id === reqId);
      if (!found) {
        await route.fulfill({ status: 404, body: '{}' });
        return;
      }
      if (action === 'RESUME' || action === 'RECONCILE') {
        found.result.state = 'FINISHED';
      } else if (action === 'ABORT') {
        found.result.state = 'ABORTED';
      }
      await route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(found) });
      return;
    }

    const runsMatch = url.pathname.match(/^\/api\/control\/pipelines\/([^/]+)\/runs$/);
    if (runsMatch && req.method() === 'GET') {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify(runsMap.get(runsMatch[1]) ?? []),
      });
      return;
    }

    if (runsMatch && req.method() === 'POST') {
      const id = runsMatch[1];
      const body = req.postDataJSON() as { requestId: string; version: number };
      seenLaunchIds.push(body.requestId);
      if (failFirstRun) {
        failFirstRun = false;
        await route.fulfill({
          status: 503,
          contentType: 'application/json',
          body: JSON.stringify({ status: 503, code: 'UNAVAILABLE', message: 'temporary timeout' }),
        });
        return;
      }
      const run = {
        id: body.requestId,
        version: body.version,
        actor: 'stage1-admin',
        createdAt: now,
        result: { nativeId: 'run-native-001', sequence: 1, state: 'FROZEN' },
      };
      runsMap.get(id)!.unshift(run);
      await route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(run) });
      return;
    }

    if (url.pathname === '/api/platform/v2/capacity') {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({
          requests: 820,
          plans: 12,
          projections: 24,
          bytes: 4096,
          archivedRows: 10,
          archivedBytes: 1024,
          limits: {
            recentPlans: 10,
            maxRequests: 1000,
            maxPlans: 1000,
            maxProjections: 2000,
            maxBytes: 134217728,
            archiveRows: 100000,
            archiveBytes: 1073741824,
          },
          warning: true,
        }),
      });
      return;
    }

    if (url.pathname === '/api/platform/v2/requests/pending') {
      await route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify([]) });
      return;
    }

    if (url.pathname.endsWith('/lineage')) {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({
          evidenceState: 'VERIFIED_LOCAL_LEDGER',
          qualityState: 'NOT_EVALUATED',
          laneId: 'lane-01',
          runId: 'run-native-001',
          sequence: 1,
          sourceRegistrationVersion: 'src-v1',
          sourceOrdinal: 1,
          sourceRevision: 'r1',
          sourceProjectionDigest: 'digest-a',
          targetRegistrationVersion: 'tgt-v1',
          mappingVersion: 'map-v1',
          manifestDigest: 'man-v1',
          nextTargetProjectionDigest: 'digest-a',
          batches: 1,
          events: 1,
          terminalKind: 'FINISHED',
          receiptId: 'rcpt-001',
        }),
      });
      return;
    }

    await route.fulfill({ status: 404, body: '{}' });
  });

  await page.goto(`${baseUrl}/console/index.html`);

  // 1. Invalid token shows clear error and clears input
  await page.fill('#eda-bearer-token', 'wrong-token');
  await page.click('button[type="submit"]');
  await expect(page.locator('.alert-error')).toContainText('认证失败');
  await expect(page.locator('#eda-bearer-token')).toHaveValue('');

  // 2. Valid token loads workspace
  await page.fill('#eda-bearer-token', 'valid-stage1-token');
  await page.click('button[type="submit"]');
  await expect(page.getByRole('heading', { name: '管道配置中心' })).toBeVisible();

  // Verify zero persistent token storage
  const storageCheck = await page.evaluate(() => ({
    local: window.localStorage.length,
    session: window.sessionStorage.length,
    cookies: document.cookie,
  }));
  expect(storageCheck).toEqual({ local: 0, session: 0, cookies: '' });

  // 3. Create platform-v2 pipeline draft
  await page.click('button:has-text("新建管道")');
  await page.fill('#pipeline-title', '库存主数据管道');
  await page.fill('#pipeline-desc', '第一阶段统一控制面验收');
  await page.click('button:has-text("创建草稿")');
  await expect(page.locator('.alert-ok')).toContainText('已创建管道');

  // 4. Edit draft -> Publish
  await page.click('button:has-text("编辑草稿")');
  await page.fill('#pipeline-title', '库存主数据管道（修订）');
  await page.click('button:has-text("保存为新草稿版本")');
  await expect(page.locator('.alert-ok')).toContainText('v2');

  await page.click('button:has-text("发布 v2")');
  await expect(page.locator('.alert-ok')).toContainText('已发布生效版本 v3');

  // 5. First launch returns 503 -> UI preserves exact requestId -> retry reuses exact same requestId
  await page.click('button:has-text("立即运行")');
  await expect(page.locator('.alert-warn')).toContainText('存在未确认的运行请求');
  await page.click('button:has-text("原请求重试")');
  await expect(page.locator('.alert-ok')).toContainText('FROZEN');
  expect(seenLaunchIds.length).toBe(2);
  expect(seenLaunchIds[0]).toBe(seenLaunchIds[1]);

  // 5b. Non-terminal FROZEN run exposes unified recovery control -> RESUME advances to FINISHED
  await page.click('button:has-text("继续执行")');
  await expect(page.locator('.alert-ok')).toContainText('FINISHED');

  // 6. Inspect lineage & diagnostics tab
  await page.click('button:has-text("查血缘")');
  await expect(page.locator('.json-box')).toContainText('VERIFIED_LOCAL_LEDGER');
  await page.click('button:has-text("刷新容量与待处理任务")');
  await expect(page.locator('.alert-warn')).toContainText('80% 预警线');

  // 7. Inspect version history
  await page.click('button[role="tab"]:has-text("版本历史")');
  await expect(page.locator('tbody tr')).toHaveCount(3);

  // 8. Disable pipeline requires inline confirmation
  await page.click('button:has-text("停用")');
  await expect(page.locator('[role="alertdialog"]')).toContainText('确认停用管道');
  await page.click('button:has-text("确认停用")');
  await expect(page.locator('.alert-ok')).toContainText('已停用');
  await expect(page.locator('button:has-text("立即运行")')).toBeDisabled();

  // 9. Switch to Routes view and create a drop pipeline from wildcard route
  await page.click('button:has-text("授权路由与引擎")');
  await expect(page.locator('tbody tr')).toHaveCount(2);
  await page.locator('tbody tr').nth(1).locator('button:has-text("以此新建管道")').click();
  await expect(page.locator('#scope-input')).toBeVisible();
  await page.fill('#scope-input', 'DEMO_SCOPE');
  await page.fill('#pipeline-title', '离线快照管道');
  await page.click('button:has-text("创建草稿")');
  await expect(page.locator('.alert-ok')).toContainText('离线快照管道');

  // 10. Logout aborts in-flight request cleanly and returns to login
  holdWorkspaceRequest = true;
  await page.click('button:has-text("刷新工作区")');
  await page.click('button:has-text("退出并清除令牌")');
  await expect(page.locator('#eda-bearer-token')).toBeVisible();
  if (releaseHeldWorkspace) releaseHeldWorkspace();

  const cspViolations = await page.evaluate(
    () => (window as unknown as { __cspViolations: string[] }).__cspViolations,
  );
  expect(cspViolations).toEqual([]);
  expect(unexpectedErrors).toEqual([]);
});

test('OBSERVER-only session hides write and run controls cleanly', async ({ page }) => {
  await page.route('**/api/control', async (route) => {
    await route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify({
        roles: ['OBSERVER'],
        routes: [
          {
            engine: 'drop',
            source: 'local-drop',
            scope: 'DEMO',
            mode: 'DROP',
            target: 'offline-fixture-v1',
          },
        ],
        pipelines: [
          {
            id: '22222222-2222-4222-8222-222222222222',
            route: {
              engine: 'drop',
              source: 'local-drop',
              scope: 'DEMO',
              mode: 'DROP',
              target: 'offline-fixture-v1',
            },
            active: 2,
            latest: {
              version: 2,
              title: '只读示例管道',
              description: '',
              binding: 'drop-full-v1',
              action: 'PUBLISHED',
              actor: 'admin',
              createdAt: '2026-12-31T08:00:00Z',
            },
          },
        ],
      }),
    });
  });
  await page.route('**/api/control/pipelines/*/history', async (route) => {
    await route.fulfill({ status: 200, contentType: 'application/json', body: '[]' });
  });
  await page.route('**/api/control/pipelines/*/runs', async (route) => {
    await route.fulfill({ status: 200, contentType: 'application/json', body: '[]' });
  });

  await page.goto(`${baseUrl}/console/index.html`);
  await page.fill('#eda-bearer-token', 'observer-token');
  await page.click('button[type="submit"]');
  await expect(page.getByRole('heading', { name: '只读示例管道' })).toBeVisible();
  await expect(page.locator('button:has-text("新建管道")')).toHaveCount(0);
  await expect(page.locator('button:has-text("编辑草稿")')).toHaveCount(0);
  await expect(page.locator('button:has-text("立即运行")')).toHaveCount(0);
  await expect(page.locator('button:has-text("停用")')).toHaveCount(0);
  await expect(page.locator('a[href="/platform-ui.html"]')).toHaveCount(0);
});
