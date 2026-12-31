import { expect, test } from '@playwright/test';

const liveBase = process.env.EDA_MVP_LIVE_BASE_URL;
const liveToken = process.env.EDA_MVP_LIVE_TOKEN;
const pgPort = process.env.EDA_MVP_PG_PORT;
const pgDb = process.env.EDA_MVP_PG_DB;
const pgUser = process.env.EDA_MVP_PG_USER;
const plmPort = process.env.EDA_MVP_PLM_PORT;

test.describe('Stage 2 MVP Full No-Code ERP (PG) + PLM (REST) Live Browser E2E', () => {
  test.skip(
    !liveBase || !liveToken || !pgPort || !pgDb || !pgUser || !plmPort,
    'Set EDA_MVP_LIVE_* environment variables to run Stage 2 live browser MVP E2E',
  );

  test('zero-code UI workflow: create PG & REST datasources -> test -> discover -> models -> mappings -> schedule -> run -> associate -> browse', async ({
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

    // 0. Login
    await page.goto(`${liveBase}/console/index.html`);
    await page.fill('#eda-bearer-token', liveToken!);
    await page.click('button[type="submit"]');
    await expect(page.getByRole('heading', { name: '管道配置中心' })).toBeVisible();

    // 1. DataSources: Create ERP PostgreSQL DataSource -> Test Connection -> Save -> Publish -> Discover
    await page.click('#nav-datasources');
    await page.click('#btn-new-pg-ds');
    await page.fill('#ds-id', 'erp-pg');
    await page.fill('#ds-scope', 'erp');
    await page.fill('#ds-title', 'ERP 物料主数据库');
    await page.fill('#ds-rtype', 'ErpMaterialRow');
    await page.fill('#pg-host', '127.0.0.1');
    await page.fill('#pg-port', pgPort!);
    await page.fill('#pg-db', pgDb!);
    await page.fill('#pg-schema', 'erp_sim');
    await page.fill('#pg-table', 'erp_materials');
    await page.fill('#pg-pks', 'material_code');
    await page.fill('#pg-user', pgUser!);
    await page.fill('#pg-cred', 'ERP_DB_PASSWORD');
    await page.click('#btn-test-ds-form');
    await expect(page.locator('.modal-card .alert-ok')).toContainText('连接测试成功');
    await page.click('#btn-save-ds-form');
    await expect(page.locator('main .alert-ok')).toContainText('ERP 物料主数据库');

    const erpRow = page.locator('tbody tr', { hasText: 'ERP 物料主数据库' });
    await erpRow.getByRole('button', { name: '发布', exact: true }).click();
    await expect(erpRow).toContainText('已发布');
    await erpRow.getByRole('button', { name: '发现元数据' }).click();
    await expect(page.locator('main')).toContainText('unit_price_text');

    // 2. DataSources: Create PLM REST DataSource -> Test Connection -> Save -> Publish -> Discover
    await page.click('#btn-new-rest-ds');
    await page.fill('#ds-id', 'plm-rest');
    await page.fill('#ds-scope', 'plm');
    await page.fill('#ds-title', 'PLM 零部件接口');
    await page.fill('#ds-rtype', 'PlmPartJson');
    await page.selectOption('#rest-scheme', 'http');
    await page.fill('#rest-host', '127.0.0.1');
    await page.fill('#rest-port', plmPort!);
    await page.fill('#rest-path', '/api/plm/parts');
    await page.fill('#rest-ptr', '/items');
    await page.fill('#rest-ids', 'part_no');
    await page.selectOption('#rest-auth', 'BEARER');
    await page.fill('#rest-cred', 'PLM_API_TOKEN');
    await page.click('#btn-test-ds-form');
    await expect(page.locator('.modal-card .alert-ok')).toContainText('连接测试成功');
    await page.click('#btn-save-ds-form');

    const plmRow = page.locator('tbody tr', { hasText: 'PLM 零部件接口' });
    await plmRow.getByRole('button', { name: '发布', exact: true }).click();
    await expect(plmRow).toContainText('已发布');
    await plmRow.getByRole('button', { name: '发现元数据' }).click();
    await expect(page.locator('main')).toContainText('lifecycle_state');

    // 3. Business Models: Create & publish standard `material` model and `part` model
    await page.click('#nav-models');
    await page.click('#btn-new-model');
    await page.fill('#model-id', 'material');
    await page.fill('#model-rtype', 'Material');
    await page.fill('#model-title', '标准物料模型');
    await page.click('#btn-add-model-field');
    await page.click('#btn-add-model-field');
    const matNames = page.locator('.model-field-name');
    const matTypes = page.locator('.model-field-type');
    await matNames.nth(0).fill('material_code');
    await matTypes.nth(0).selectOption('STRING');
    await matNames.nth(1).fill('name');
    await matTypes.nth(1).selectOption('STRING');
    await matNames.nth(2).fill('unit_price');
    await matTypes.nth(2).selectOption('DECIMAL');
    await page.click('#btn-save-model-form');
    await page
      .locator('tbody tr', { hasText: '标准物料模型' })
      .getByRole('button', { name: '发布', exact: true })
      .click();

    await page.click('#btn-new-model');
    await page.fill('#model-id', 'part');
    await page.fill('#model-rtype', 'Part');
    await page.fill('#model-title', '标准零部件模型');
    await page.click('#btn-add-model-field');
    await page.click('#btn-add-model-field');
    await page.click('#btn-add-model-field');
    const partNames = page.locator('.model-field-name');
    const partTypes = page.locator('.model-field-type');
    await partNames.nth(0).fill('part_no');
    await partTypes.nth(0).selectOption('STRING');
    await partNames.nth(1).fill('title');
    await partTypes.nth(1).selectOption('STRING');
    await partNames.nth(2).fill('material_code');
    await partTypes.nth(2).selectOption('STRING');
    await partNames.nth(3).fill('status');
    await partTypes.nth(3).selectOption('STRING');
    await page.click('#btn-save-model-form');
    await page
      .locator('tbody tr', { hasText: '标准零部件模型' })
      .getByRole('button', { name: '发布', exact: true })
      .click();

    // 4. Visual Field Mapping 1: ERP -> Material (TRIM_ASCII + STRING_TO_DECIMAL) -> Preview -> Assemble Pipeline
    await page.click('#nav-mappings');
    await page.selectOption('#map-ds-select', 'erp-pg');
    await page.selectOption('#map-model-select', 'material');
    await page.fill('#map-pipeline-title', 'ERP 物料同步管道');
    await page.click('#btn-load-source-fields');

    const matNameRow = page.locator('tr[data-target-field="name"]');
    await matNameRow.locator('.rule-source-select').selectOption('material_name');
    await matNameRow.locator('.rule-op-select').selectOption('TRIM_ASCII');

    const matPriceRow = page.locator('tr[data-target-field="unit_price"]');
    await matPriceRow.locator('.rule-source-select').selectOption('unit_price_text');
    await matPriceRow.locator('.rule-op-select').selectOption('STRING_TO_DECIMAL');

    await page.click('#btn-preview-mapping');
    await expect(page.locator('main .alert-ok')).toContainText('在线预览通过');
    await page.click('#btn-assemble-mapping');

    // Automatically navigated to Pipelines -> configure schedule (60s) & run ERP pipeline!
    await expect(page.getByRole('heading', { name: '管道配置中心' })).toBeVisible();
    await page.getByRole('tab', { name: '定时采集调度' }).click();
    await page.selectOption('#sched-interval', '60');
    await page.click('#btn-save-schedule');
    await expect(page.locator('main .alert-ok')).toContainText('60 秒');
    await page.getByRole('button', { name: '立即运行', exact: true }).click();
    await expect(page.locator('main .alert-ok')).toContainText('FINISHED');

    // 5. Visual Field Mapping 2: PLM -> Part (including DICTIONARY mapping REL->已发布, WIP->研制中) -> Preview -> Assemble & Run
    await page.click('#nav-mappings');
    await page.selectOption('#map-ds-select', 'plm-rest');
    await page.selectOption('#map-model-select', 'part');
    await page.fill('#map-pipeline-title', 'PLM 零部件同步管道');
    await page.click('#btn-load-source-fields');

    const partTitleRow = page.locator('tr[data-target-field="title"]');
    await partTitleRow.locator('.rule-source-select').selectOption('part_title');

    const partMatRow = page.locator('tr[data-target-field="material_code"]');
    await partMatRow.locator('.rule-source-select').selectOption('mat_code');

    const partStatusRow = page.locator('tr[data-target-field="status"]');
    await partStatusRow.locator('.rule-source-select').selectOption('lifecycle_state');
    await partStatusRow.locator('.rule-op-select').selectOption('DICTIONARY');
    await partStatusRow.locator('.add-dict-btn').click();
    await partStatusRow.locator('.dict-key-input').nth(0).fill('REL');
    await partStatusRow.locator('.dict-val-input').nth(0).fill('已发布');
    await partStatusRow.locator('.dict-key-input').nth(1).fill('WIP');
    await partStatusRow.locator('.dict-val-input').nth(1).fill('研制中');

    await page.click('#btn-preview-mapping');
    await expect(page.locator('main .alert-ok')).toContainText('在线预览通过');
    await page.click('#btn-assemble-mapping');

    await expect(page.getByRole('heading', { name: '管道配置中心' })).toBeVisible();
    await page.getByRole('button', { name: '立即运行', exact: true }).click();
    await expect(page.locator('main .alert-ok')).toContainText('FINISHED');

    // 6. Cross-System Business Association: ERP Material <-> PLM Part on material_code (1:N)
    await page.click('#nav-associations');
    await page.click('#btn-new-assoc');
    await page.fill('#assoc-id', 'erp-plm-mat-part');
    await page.fill('#assoc-title', '物料关联设计零部件');
    await page.selectOption('#assoc-left', 'erp-pg__material');
    await page.selectOption('#assoc-right', 'plm-rest__part');
    await page.selectOption('#assoc-card', 'ONE_TO_MANY');
    await page.locator('.assoc-left-field').first().selectOption('material_code');
    await page.locator('.assoc-right-field').first().selectOption('material_code');
    await page.click('#btn-save-assoc-form');
    await expect(page.locator('main .alert-ok')).toContainText('物料关联设计零部件');
    await expect(page.locator('tbody tr', { hasText: '物料关联设计零部件' })).toContainText('ACTIVE');

    // 7. Data Browser: Browse canonical materials, click MAT-1001, verify converted decimal & linked PLM parts!
    await page.click('#nav-browser');
    await page.selectOption('#browser-model-select', 'material');
    await page.fill('#browser-search-input', 'MAT-1001');
    await page.click('#btn-search-records');
    const matItem = page.locator('.pipeline-item-btn', { hasText: 'MAT-1001' });
    await expect(matItem).toContainText('2 条跨系统关联');
    await matItem.click();

    const detailRegion = page.getByRole('region', { name: '单实体跨系统关联与血缘详情' });
    await expect(detailRegion).toContainText('128.5');
    await expect(detailRegion).toContainText('PRT-9001');
    await expect(detailRegion).toContainText('PRT-9002');
    await expect(detailRegion).toContainText('已发布');
    await expect(detailRegion).toContainText('研制中');

    const cspViolations = await page.evaluate(
      () => (window as unknown as { __cspViolations: string[] }).__cspViolations,
    );
    expect(cspViolations).toEqual([]);
    expect(unexpectedErrors).toEqual([]);
  });
});
