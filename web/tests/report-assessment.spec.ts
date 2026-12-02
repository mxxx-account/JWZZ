import { randomUUID } from "node:crypto";
import { expect, test, type APIRequestContext, type Page } from "@playwright/test";

const base = process.env.TEST_API_URL ?? "http://localhost:8080";
const password = "SyntheticSummaryTest123!";

async function csrf(client: APIRequestContext) {
  const response = await client.get(`${base}/api/auth/csrf`);
  expect(response.ok()).toBe(true);
  return { "X-XSRF-TOKEN": (await response.json()).token };
}

async function signIn(client: APIRequestContext) {
  const email = `e2e-summary-${randomUUID()}@example.invalid`;
  const registered = await client.post(`${base}/api/auth/register`, {
    headers: await csrf(client), data: { email, name: "三态摘要虚构用户", role: "USER", password },
  });
  expect(registered.ok()).toBe(true);
  const loggedIn = await client.post(`${base}/api/auth/login`, {
    headers: await csrf(client), form: { email, password },
  });
  expect(loggedIn.ok()).toBe(true);
}

async function report(client: APIRequestContext, category: string,
                      values: Record<string, { value: number; unit: string }>, context?: string) {
  const entry = await client.post(`${base}/api/indicators`, {
    headers: await csrf(client), data: { measuredAt: "2026-01-04T08:00", category, context, ageYears: 22, pregnant: false, values },
  });
  expect(entry.ok()).toBe(true);
  const result = await client.post(`${base}/api/reports`, {
    headers: await csrf(client), data: { entryId: (await entry.json()).entryId },
  });
  expect(result.ok()).toBe(true);
  return (await result.json()).id as number;
}

async function selectReport(page: Page, id: number) {
  await page.locator(".archive-row").filter({ hasText: new RegExp(`#${id}(?!\\d)`) }).click();
  await expect(page.locator(".archive-detail .report-heading small")).toHaveText(new RegExp(`^#${id}\\s`));
}

const mmol = (value: number) => ({ value, unit: "mmol/L" });
const mmHg = (value: number) => ({ value, unit: "mmHg" });

test("三态反馈、依据与覆盖范围，切换报告不混用结果", async ({ page }) => {
  await signIn(page.request);
  const attention = await report(page.request, "GLUCOSE", { blood_glucose: mmol(6.8) }, "FASTING_PLASMA");
  const noFlag = await report(page.request, "BP", { systolic_bp: mmHg(115), diastolic_bp: mmHg(76) }, "HOME");
  const unspecified = await report(page.request, "BP", { systolic_bp: mmHg(144), diastolic_bp: mmHg(86) });
  const ldlOnly = await report(page.request, "LIPID", { ldl_cholesterol: mmol(2.5) }, "FASTING");
  await page.goto("/patient?view=reports");
  const card = page.getByRole("region", { name: "报告摘要" });

  await selectReport(page, ldlOnly);
  await expect(card.getByText("暂不能判断", { exact: true })).toBeVisible();
  await expect(card.locator("dl")).toContainText("LDL 胆固醇");
  await expect(card.getByText("已检查项目中未见提示", { exact: true })).toHaveCount(0);
  await card.getByText("查看原始记录", { exact: true }).click();
  await expect(card.getByText(/LDL 胆固醇：2.5/)).toBeVisible();

  await selectReport(page, unspecified);
  await expect(card.getByText("暂不能判断", { exact: true })).toBeVisible();
  await expect(card.getByText("这次没有记录可用于判读的测量条件。", { exact: true })).toBeVisible();
  await expect(card.locator("dl")).not.toContainText("LDL");
  await expect(card.getByRole("link", { name: "就这份报告咨询" })).toHaveAttribute("href", `#consultation-report-${unspecified}`);

  await selectReport(page, attention);
  await expect(card.getByText("有指标需要关注", { exact: true })).toBeVisible();
  await expect(card.getByText("研发演示 · 规则待临床审核", { exact: true })).toBeVisible();
  await card.getByText("查看依据与覆盖范围", { exact: true }).click();
  await expect(card.getByRole("link", { name: /规则来源/ })).toBeVisible();
  await expect(card.getByText(/快照规则版本/)).toBeVisible();

  await selectReport(page, noFlag);
  await expect(card.getByText("已检查项目中未见提示", { exact: true })).toBeVisible();
  await expect(card.getByText(/不代表整体健康/)).toBeVisible();
  await card.getByRole("button", { name: "查看同类指标趋势", exact: true }).click();
  await expect(page).toHaveURL(/view=trends/);
  const consultations = await page.request.get(`${base}/api/consultations`);
  expect(await consultations.json()).toEqual([]);
});

test("摘要接口不可用可重试，不阻断原始报告与咨询", async ({ page }) => {
  await signIn(page.request);
  const id = await report(page.request, "BP", { systolic_bp: mmHg(115), diastolic_bp: mmHg(76) }, "HOME");
  const endpoint = `**/api/reports/${id}/summary`;
  await page.route(endpoint, route => route.fulfill({
    status: 503, json: { message: "模拟临时不可用" },
  }));
  await page.goto("/patient?view=reports");
  await selectReport(page, id);
  const card = page.getByRole("region", { name: "报告摘要" });
  await expect(card.getByText(/报告摘要暂时无法加载/)).toBeVisible();
  await card.getByText("查看原始记录", { exact: true }).click();
  await expect(card.getByText(/收缩压：115/)).toBeVisible();
  await expect(page.getByRole("region", { name: "咨询医生" })).toBeVisible();
  await page.unroute(endpoint);
  await card.getByRole("button", { name: "重试摘要" }).click();
  await expect(card.getByText("已检查项目中未见提示", { exact: true })).toBeVisible();
});

test("报告列表顶部按状态筛选整个档案，清空后显示全部", async ({ page }) => {
  await signIn(page.request);
  const attention = await report(page.request, "GLUCOSE", { blood_glucose: mmol(6.8) }, "FASTING_PLASMA");
  const missing = await report(page.request, "LIPID", { ldl_cholesterol: mmol(2.5) }, "FASTING");
  for (let i = 0; i < 12; i++) {
    await report(page.request, "BP", { systolic_bp: mmHg(115), diastolic_bp: mmHg(76) }, "HOME");
  }
  await page.goto("/patient?view=reports");
  const group = page.getByRole("group", { name: "按报告摘要状态筛选" });
  const list = page.locator(".archive-list");
  const attentionRow = list.locator(".archive-row").filter({ hasText: new RegExp(`#${attention}(?!\\d)`) });
  const missingRow = list.locator(".archive-row").filter({ hasText: new RegExp(`#${missing}(?!\\d)`) });
  await expect(group.getByRole("button", { name: "全部", exact: true })).toHaveAttribute("aria-pressed", "true");
  for (const width of [1280, 1024, 375]) {
    await page.setViewportSize({ width, height: 800 });
    const layout = await group.evaluate(element => ({
      tops: [...element.querySelectorAll("button")].map(button => Math.round(button.getBoundingClientRect().top)),
      contentWidth: element.scrollWidth,
      visibleWidth: element.clientWidth,
    }));
    expect(layout.tops, `四个按钮在 ${width}px 下处于同一行`).toHaveLength(4);
    expect(new Set(layout.tops).size).toBe(1);
    expect(layout.contentWidth).toBeLessThanOrEqual(layout.visibleWidth);
  }
  await page.setViewportSize({ width: 1280, height: 800 });
  await expect(list.locator(".archive-list-head")).toHaveText("找到 14 份报告");
  await expect(attentionRow).toHaveCount(0);
  await group.getByRole("button", { name: "需要关注", exact: true }).click();
  await expect(list.locator(".archive-list-head")).toHaveText("找到 1 份报告");
  await expect(attentionRow).toBeVisible();
  await expect(page.getByRole("region", { name: "报告摘要" }).getByText("有指标需要关注", { exact: true })).toBeVisible();
  await group.getByRole("button", { name: "未见提示", exact: true }).click();
  await expect(list.locator(".archive-list-head")).toHaveText("找到 12 份报告");
  await expect(attentionRow).toHaveCount(0);
  await group.getByRole("button", { name: "暂不能判断", exact: true }).click();
  await expect(missingRow).toBeVisible();
  await expect(list.locator(".archive-list-head")).toHaveText("找到 1 份报告");
  await page.getByLabel("指标类别").selectOption("BP");
  await page.getByRole("button", { name: "查找报告", exact: true }).click();
  await expect(list.getByText(/没有符合条件的报告/)).toBeVisible();
  await page.getByRole("button", { name: "清空筛选" }).click();
  await expect(list.locator(".archive-list-head")).toHaveText("找到 14 份报告");
  await expect(group.getByRole("button", { name: "全部", exact: true })).toHaveAttribute("aria-pressed", "true");
});
