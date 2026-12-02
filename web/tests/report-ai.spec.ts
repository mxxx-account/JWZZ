import { randomUUID } from "node:crypto";
import { expect, test, type APIRequestContext, type Page } from "@playwright/test";

const base = process.env.TEST_API_URL ?? "http://localhost:8080";
const fake = process.env.TEST_REPORT_AI_PROVIDER_URL;
const settings = "/api/reports/ai-preference";
const assessment = (id: number) => `/api/reports/${id}/ai-analysis`;
test.skip(!fake, "Requires isolated report AI server and loopback model fixture");

async function csrf(client: APIRequestContext) {
  const res = await client.get(base + "/api/auth/csrf");
  expect(res.ok()).toBe(true);
  return { "X-XSRF-TOKEN": (await res.json()).token };
}

async function login(client: APIRequestContext, role: "USER" | "DOCTOR" = "USER") {
  const email = `e2e-ai-${randomUUID()}@example.invalid`;
  const password = "SyntheticReportAi123!";
  const registered = await client.post(base + "/api/auth/register", {
    headers: await csrf(client), data: { email, name: "虚构测试账号", password, role, ...(role === "DOCTOR" ? { specialty: "GENERAL" } : {}) },
  });
  expect(registered.ok()).toBe(true);
  expect((await client.post(base + "/api/auth/login", { headers: await csrf(client), form: { email, password } })).ok()).toBe(true);
}

async function entry(client: APIRequestContext, category: string, values: object, context?: string, ageYears = 28) {
  const res = await client.post(base + "/api/indicators", {
    headers: await csrf(client), data: { category, values, measuredAt: "2026-01-04T08:00", context, ageYears, pregnant: false },
  });
  expect(res.ok()).toBe(true);
  return (await res.json()).entryId as string;
}

async function generate(client: APIRequestContext, entryId: string, headers?: Record<string, string>) {
  const res = await client.post(base + "/api/reports", { headers: headers ?? await csrf(client), data: { entryId } });
  expect(res.ok()).toBe(true);
  return (await res.json()).id as number;
}

async function getState(client: APIRequestContext, id: number) {
  const res = await client.get(base + assessment(id));
  expect(res.ok()).toBe(true);
  expect(res.headers()["cache-control"]).toBe("no-store");
  return res.json();
}

async function fillPressure(page: Page, reading: string) {
  await page.goto("/patient");
  await page.getByRole("spinbutton", { name: "测量时年龄" }).fill("28");
  await page.getByLabel("测量时是否处于妊娠期").selectOption("NO");
  await page.getByLabel("收缩压", { exact: true }).fill(reading);
  await page.getByLabel("舒张压", { exact: true }).fill("80");
  await page.getByRole("button", { name: "保存记录" }).click();
  await page.getByRole("button", { name: "生成报告", exact: true }).click();
}

test("拒绝仍生成报告，第一次接受后自动调用，刷新复用数据库结果，撤回后停止", async ({ page, browser, request }) => {
  await login(page.request);
  await fillPressure(page, "124.01");
  const dialog = page.getByRole("dialog");
  await expect(dialog).toBeVisible();
  await dialog.getByRole("button", { name: "仅生成报告" }).click();
  await expect(page).toHaveURL(/view=reports/);
  await expect(page.getByText("暂不能判断", { exact: true }).last()).toBeVisible();
  await page.getByRole("button", { name: "AI 解读设置" }).click();
  await dialog.getByRole("button", { name: "同意并开启自动解读" }).click();
  await expect(dialog).not.toBeVisible();
  await fillPressure(page, "125.02");
  await expect(page).toHaveURL(/view=reports/);
  await expect(dialog).not.toBeVisible();
  const card = page.getByRole("region", { name: "报告摘要" });
  await expect(card.getByText(/收缩压 125.02 mmHg/)).toBeVisible();
  await expect(card.getByRole("heading", { name: "为什么暂不能判断" })).toBeVisible();
  await expect(card.getByText(/带上收缩压的原始记录/)).toBeVisible();
  await expect(card.getByRole("heading", { name: "可以问医生什么" })).toBeVisible();
  await card.getByRole("button", { name: "填入咨询", exact: true }).first().click();
  await expect(page.getByRole("textbox", { name: "咨询问题" })).toHaveValue("您好，这次收缩压的结果需要结合哪些测量信息一起看？");
  expect(await (await page.request.get(base + "/api/consultations")).json()).toEqual([]);
  const info = await page.locator(".archive-detail .report-heading small").textContent();
  const id = Number(info?.match(/^#(\d+)/)?.[1]);
  expect(id).toBeGreaterThan(0);
  expect(await getState(page.request, id)).toMatchObject({
    status: "DONE", model: "synthetic-deepseek", detail: {
      why: expect.stringContaining("收缩压 125.02 mmHg"),
      additionalInfo: expect.stringContaining("同条件"),
      questions: expect.arrayContaining(["您好，这次收缩压的结果需要结合哪些测量信息一起看？"]),
    },
  });
  await page.reload();
  await expect(card.getByText(/收缩压 125.02 mmHg/)).toBeVisible();
  expect(await (await request.get(fake + "/stats")).json()).toMatchObject({ "125.02": 1 });
  expect((await (await request.get(fake + "/stats")).json())["124.01"]).toBeUndefined();

  const other = await browser.newContext();
  try {
    await login(other.request);
    expect((await other.request.get(base + assessment(id))).status()).toBe(404);
  } finally { await other.close(); }
  const doctor = await browser.newContext();
  try {
    await login(doctor.request, "DOCTOR");
    expect((await doctor.request.get(base + settings)).status()).toBe(403);
    expect((await doctor.request.get(base + assessment(id))).status()).toBe(403);
  } finally { await doctor.close(); }

  await page.getByRole("button", { name: "AI 解读设置" }).click();
  await dialog.getByRole("button", { name: "关闭并移除 AI 解读" }).click();
  await expect(card.getByText(/收缩压 125.02 mmHg/)).toHaveCount(0);
  expect(await getState(page.request, id)).toMatchObject({ status: "CANCELLED", content: null, detail: null, model: null });
  const laterEntry = await entry(page.request, "LIPID", { ldl_cholesterol: { value: 2.09, unit: "mmol/L" } }, "FASTING");
  const later = await generate(page.request, laterEntry);
  expect(await getState(page.request, later)).toMatchObject({ status: "NOT_REQUESTED", content: null });
});

test("并发重复生成只触发一次，未成年人不发出，输出不合格时保留规则结果", async ({ page, request }) => {
  await login(page.request);
  const preference = await (await page.request.get(base + settings)).json();
  expect(preference).toMatchObject({ available: true, enabled: false, decided: false });
  expect((await page.request.put(base + settings, {
    headers: await csrf(page.request), data: { enabled: true, consentVersion: "obsolete" },
  })).status()).toBe(409);
  expect((await page.request.put(base + settings, {
    headers: await csrf(page.request), data: { enabled: true, consentVersion: preference.consentVersion },
  })).ok()).toBe(true);
  const mmol = (value: number) => ({ value, unit: "mmol/L" });
  const uuid = await entry(page.request, "GLUCOSE", { blood_glucose: mmol(6.21) }, "FASTING_PLASMA");
  const headers = await csrf(page.request);
  const pair = await Promise.all([generate(page.request, uuid, headers), generate(page.request, uuid, headers)]);
  expect(pair[0]).toBe(pair[1]);
  await expect.poll(async () => (await getState(page.request, pair[0])).status).toBe("DONE");
  expect(await (await request.get(fake + "/stats")).json()).toMatchObject({ "6.21": 1 });
  await page.goto("/patient?view=reports");
  await expect(page.getByRole("heading", { name: "为什么值得关注" })).toBeVisible();
  const minor = await entry(page.request, "LIPID", { triglycerides: mmol(3.41) }, "FASTING", 16);
  expect(await getState(page.request, await generate(page.request, minor))).toMatchObject({ status: "NOT_REQUESTED" });
  const invalid = await entry(page.request, "GLUCOSE", { blood_glucose: mmol(5.55) }, "FASTING_PLASMA");
  const id = await generate(page.request, invalid);
  await expect.poll(async () => (await getState(page.request, id)).status).toBe("FAILED");
  await page.goto("/patient?view=reports");
  const card = page.getByRole("region", { name: "报告摘要" });
  await expect(card.getByText("AI 解读暂不可用，以下为规则说明。")).toBeVisible();
  await expect(card.getByText("查看原始记录", { exact: true })).toBeVisible();
  expect((await (await request.get(fake + "/stats")).json())["3.41"]).toBeUndefined();
});
