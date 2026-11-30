import fs from 'node:fs';
import { expect, test } from '@playwright/test';

const API_URL = process.env.E2E_API_URL;
const TARGET_URL = process.env.E2E_TARGET_URL;
const JOB_SECRET = process.env.E2E_SECRET;
const USER_PASSWORD = process.env.E2E_USER_PASSWORD;

async function waitForRunState(page, state) {
  await expect
    .poll(
      async () => {
        const refresh = page.getByRole('button', { name: 'Refresh runs' });
        if ((await refresh.isVisible()) && (await refresh.isEnabled())) {
          await refresh.click();
        }
        return page
          .locator('table .status-badge')
          .filter({ hasText: new RegExp(`^${state}$`) })
          .count();
      },
      { timeout: 60000, intervals: [250, 500, 1000, 2000] },
    )
    .toBeGreaterThan(0);
}

async function createHttpJob(page, name, url, { maxAttempts, retryBackoff, timeout } = {}) {
  await page.getByRole('link', { name: 'New job' }).first().click();
  await expect(page.getByRole('heading', { name: 'Create job' })).toBeVisible();
  await page.getByLabel('Name', { exact: true }).fill(name);
  await page.getByLabel('URL', { exact: true }).fill(url);
  if (maxAttempts !== undefined) {
    await page.getByLabel('Max attempts').fill(String(maxAttempts));
  }
  if (retryBackoff !== undefined) {
    await page.getByLabel('Retry backoff (seconds)').fill(String(retryBackoff));
  }
  if (timeout !== undefined) {
    await page.getByLabel('Timeout (seconds)').fill(String(timeout));
  }
  await page.getByRole('button', { name: 'Create job' }).click();
  await expect(page).toHaveURL(/\/jobs\/[0-9a-f-]+$/);
  return page.url().split('/').pop();
}

async function createReportJob(page, name, reportName = 'jobs-summary') {
  await page.getByRole('link', { name: 'New job' }).first().click();
  await expect(page.getByRole('heading', { name: 'Create job' })).toBeVisible();
  await page.getByLabel('Name', { exact: true }).fill(name);
  await page.getByLabel('Job type').selectOption('REPORT');
  await page.getByLabel('Report').selectOption(reportName);
  await page.getByRole('button', { name: 'Create job' }).click();
  await expect(page).toHaveURL(/\/jobs\/[0-9a-f-]+$/);
  return page.url().split('/').pop();
}

test('Session F browser journey', async ({ page, request }) => {
  const email = `e2e-${Date.now()}@example.com`;
  const successName = `E2E success ${Date.now()}`;
  const failureName = `E2E failure ${Date.now()}`;
  const secretName = `E2E secret ${Date.now()}`;

  await page.goto('/register');
  await page.getByLabel('Email', { exact: true }).fill(email);
  await page.getByLabel('Password', { exact: true }).fill(USER_PASSWORD);
  await page.getByLabel('Confirm password').fill(USER_PASSWORD);
  await page.getByRole('button', { name: 'Register' }).click();
  await expect(page.getByRole('heading', { name: 'Jobs', level: 1 })).toBeVisible();

  await page.getByRole('button', { name: 'Log out' }).click();
  await expect(page.getByRole('heading', { name: 'Log in to TaskForge' })).toBeVisible();
  await page.getByLabel('Email', { exact: true }).fill(email);
  await page.getByLabel('Password', { exact: true }).fill(USER_PASSWORD);
  await page.getByRole('button', { name: 'Log in' }).click();
  await expect(page.getByRole('heading', { name: 'Jobs', level: 1 })).toBeVisible();

  const successJobId = await createHttpJob(page, successName, `${TARGET_URL}/ok`);
  await expect(page.getByRole('heading', { name: successName })).toBeVisible();
  await page.getByRole('button', { name: 'Trigger now' }).click();
  await waitForRunState(page, 'SUCCEEDED');
  await page.getByRole('link', { name: 'View run' }).first().click();
  await expect(page.getByRole('heading', { name: /^Run / })).toBeVisible();
  await expect(page.getByRole('heading', { name: 'Attempts' })).toBeVisible();
  await expect(page.getByRole('heading', { name: 'Logs' })).toBeVisible();
  await expect(page.locator('.log-list li').first()).toBeVisible();

  await page.getByRole('link', { name: 'Jobs', exact: true }).click();
  await expect(page.getByRole('heading', { name: 'Jobs', level: 1 })).toBeVisible();

  await createHttpJob(page, failureName, `${TARGET_URL}/fail500`, {
    maxAttempts: 3,
    retryBackoff: 0,
    timeout: 5,
  });
  await page.getByRole('button', { name: 'Trigger now' }).click();
  await waitForRunState(page, 'DEAD');
  await page.getByRole('link', { name: 'View run' }).first().click();
  await expect(page.locator('table .status-badge').filter({ hasText: /^DEAD$/ })).toBeVisible();
  const attemptRows = page
    .locator('section.panel')
    .filter({ has: page.getByRole('heading', { name: 'Attempts' }) })
    .locator('tbody tr');
  await expect(attemptRows).toHaveCount(3);
  await expect(page.locator('.log-list')).toContainText('HTTP 500');

  await page.getByRole('button', { name: 'Explain failure' }).click();
  await expect(page.getByText('AI diagnosis is not enabled for this TaskForge instance.')).toBeVisible();

  const token = await page.evaluate(() => sessionStorage.getItem('taskforge_token'));
  const createdSecretJob = await request.post(`${API_URL}/api/jobs`, {
    headers: { Authorization: `Bearer ${token}` },
    data: {
      name: secretName,
      jobType: 'HTTP',
      params: {
        url: `${TARGET_URL}/secret-ok`,
        method: 'GET',
        headers: { Authorization: `Bearer ${JOB_SECRET}` },
      },
      scheduleKind: 'MANUAL',
      timeZone: 'UTC',
      maxAttempts: 1,
      retryBackoffSeconds: 0,
      timeoutSeconds: 5,
    },
  });
  expect(createdSecretJob.ok()).toBeTruthy();
  const secretJob = await createdSecretJob.json();

  await page.goto(`/jobs/${secretJob.id}/edit`);
  await expect(page.getByLabel('Headers (JSON)')).toHaveValue(/"Authorization"\s*:\s*"\[REDACTED\]"/);
  const editedSecretName = `${secretName} edited`;
  await page.getByLabel('Name', { exact: true }).fill(editedSecretName);
  await page.getByRole('button', { name: 'Save changes' }).click();
  await expect(page).toHaveURL(new RegExp(`/jobs/${secretJob.id}$`));
  await expect(page.getByRole('heading', { name: editedSecretName })).toBeVisible();
  await page.getByRole('button', { name: 'Trigger now' }).click();
  await waitForRunState(page, 'SUCCEEDED');

  await page.getByRole('link', { name: 'Workers' }).click();
  await expect(page.getByRole('heading', { name: 'Workers', level: 1 })).toBeVisible();
  await expect(page.locator('table .status-badge').filter({ hasText: /^LIVE$/ }).first()).toBeVisible();

  await page.getByRole('link', { name: 'Jobs', exact: true }).click();
  const successRow = page.getByRole('row').filter({ hasText: successName });
  await expect(successRow).toBeVisible();
  page.once('dialog', (dialog) => dialog.accept());
  await successRow.getByRole('button', { name: 'Delete' }).click();
  await expect(successRow).toHaveCount(0);

  await page.goto(`/jobs/${successJobId}`);
  await expect(page.getByRole('heading', { name: 'Deleted job history' })).toBeVisible();
  await expect(page.locator('table .status-badge').filter({ hasText: /^SUCCEEDED$/ })).toBeVisible();

  await page.getByRole('button', { name: 'Log out' }).click();
  await expect(page.getByRole('heading', { name: 'Log in to TaskForge' })).toBeVisible();
  expect(await page.evaluate(() => sessionStorage.getItem('taskforge_token'))).toBeNull();
});

test('Session F report download', async ({ page }) => {
  const email = `e2e-report-${Date.now()}@example.com`;
  const reportName = `E2E report ${Date.now()}`;

  await page.goto('/register');
  await page.getByLabel('Email', { exact: true }).fill(email);
  await page.getByLabel('Password', { exact: true }).fill(USER_PASSWORD);
  await page.getByLabel('Confirm password').fill(USER_PASSWORD);
  await page.getByRole('button', { name: 'Register' }).click();
  await expect(page.getByRole('heading', { name: 'Jobs', level: 1 })).toBeVisible();

  const jobId = await createReportJob(page, reportName);
  await expect(page.getByRole('heading', { name: reportName })).toBeVisible();
  await page.getByRole('button', { name: 'Trigger now' }).click();
  await waitForRunState(page, 'SUCCEEDED');

  await page.getByRole('link', { name: 'View run' }).first().click();
  await expect(page.getByRole('heading', { name: 'Result output preview' })).toBeVisible();
  await expect(page.locator('.output-preview')).toContainText('job_id,name,job_type');
  const runId = page.url().split('/').pop();

  const [download] = await Promise.all([
    page.waitForEvent('download'),
    page.getByRole('button', { name: 'Download CSV' }).click(),
  ]);
  expect(download.suggestedFilename()).toContain(runId);
  expect(download.suggestedFilename().endsWith('.csv')).toBe(true);
  const content = fs.readFileSync(await download.path(), 'utf8');
  expect(content.startsWith('job_id,name,job_type')).toBe(true);
  expect(content).toContain(reportName);

  await page.goto(`/jobs/${jobId}`);
  const latestReport = page.getByRole('link', { name: 'Latest report' });
  await expect(latestReport).toBeVisible();
  const [latestDownload] = await Promise.all([
    page.waitForEvent('download'),
    latestReport.click(),
  ]);
  const latestContent = fs.readFileSync(await latestDownload.path(), 'utf8');
  expect(latestContent).toBe(content);
});
