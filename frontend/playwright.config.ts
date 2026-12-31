import fs from 'node:fs';
import { defineConfig } from '@playwright/test';

const systemChrome = '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome';
const useSystemChrome = !process.env.PLAYWRIGHT_BROWSERS_PATH && fs.existsSync(systemChrome);

export default defineConfig({
  testDir: './tests',
  timeout: 30_000,
  fullyParallel: false,
  retries: 0,
  reporter: 'list',
  use: {
    headless: true,
    viewport: { width: 1400, height: 900 },
    ...(useSystemChrome ? { channel: 'chrome' as const } : {}),
  },
});
