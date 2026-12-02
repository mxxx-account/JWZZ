import { randomUUID } from "node:crypto";
import { expect, test, type APIRequestContext, type Page } from "@playwright/test";

const apiBase = process.env.TEST_API_URL ?? "http://localhost:8080";
const password = "SyntheticAssistantTest123!";
const assistantName = "报告解读与咨询准备";

async function csrf(client: APIRequestContext): Promise<string> {
  const response = await client.get(`${apiBase}/api/auth/csrf`);
  expect(response.ok()).toBe(true);
  return (await response.json()).token;
}

async function api<T = void>(client: APIRequestContext, path: string, method = "GET", data?: unknown): Promise<T> {
  const headers = method === "GET" ? undefined : { "X-XSRF-TOKEN": await csrf(client) };
  const response = await client.fetch(`${apiBase}${path}`, { method, headers, data });
  expect(response.ok(), `${method} ${path}: HTTP ${response.status()}`).toBe(true);
  return response.status() === 204 ? undefined as T : await response.json() as T;
}

async function loginSynthetic(client: APIRequestContext, role: "USER" | "DOCTOR") {
  const email = `e2e-assistant-${role.toLowerCase()}-${randomUUID()}@example.invalid`;
  const name = role === "USER" ? "助手验收用户" : "助手验收医生";
  await api(client, "/api/auth/register", "POST", { email, name, password, role, specialty: role === "DOCTOR" ? "GENERAL" : undefined });
  const login = await client.post(`${apiBase}/api/auth/login`, {
    headers: { "X-XSRF-TOKEN": await csrf(client) },
    form: { email, password },
  });
  expect(login.ok()).toBe(true);
  return email;
}

async function reading(client: APIRequestContext, measuredAt: string, context: "HOME" | "CLINIC", systolic: number, diastolic: number) {
  const result = await api<{ entryId: string }>(client, "/api/indicators", "POST", {
    category: "BP", measuredAt, context, ageYears: 22, pregnant: false,
    values: { systolic_bp: { value: systolic, unit: "mmHg" }, diastolic_bp: { value: diastolic, unit: "mmHg" } },
  });
  return result.entryId;
}

async function generateReport(client: APIRequestContext, entryId: string) {
  return (await api<{ id: number }>(client, "/api/reports", "POST", { entryId })).id;
}

async function selectReport(page: Page, id: number) {
  const row = page.locator(".archive-row").filter({ hasText: new RegExp(`#${id}(?!\\d)`) });
  await row.click();
  await expect(row).toHaveAttribute("aria-current", "true");
  await expect(page.locator(".archive-detail .report-heading small")).toHaveText(new RegExp(`^#${id}\\s`));
  const extra = page.getByText("详细解读与准备工具", { exact: true });
  if (!(await extra.evaluate(element => element.parentElement instanceof HTMLDetailsElement && element.parentElement.open)))
    await extra.click();
}

function assistant(page: Page) { return page.getByRole("region", { name: assistantName }); }
function generateButton(page: Page) { return assistant(page).getByRole("button", { name: "生成咨询草稿", exact: true }); }
function draftInput(page: Page) { return assistant(page).getByRole("textbox", { name: "咨询草稿", exact: true }); }
function questionInput(page: Page) { return page.getByRole("textbox", { name: "咨询问题", exact: true }); }

test("血压、血糖、血脂使用一致的双栏且桌面录入不用滚动", async ({ page }) => {
  await loginSynthetic(page.request, "USER");
  await page.setViewportSize({ width: 1280, height: 720 });
  await page.goto("/patient");
  await expect(page.getByRole("heading", { name: "录入体检指标", exact: true })).toBeVisible();
  for (const category of ["血压", "血糖", "血脂"]) {
    await page.getByRole("button", { name: category, exact: true }).click();
    if (category === "血糖") await page.getByRole("button", { name: /添加糖化血红蛋白/ }).click();
    await expect(page.getByRole("button", { name: "保存记录" })).toBeInViewport({ ratio: 1 });
    const fits = await page.evaluate(() => {
      const root = document.documentElement;
      return root.scrollHeight <= innerHeight && root.scrollWidth <= innerWidth;
    });
    expect(fits, `${category}完整录入页应在桌面视口内`).toBe(true);
    const values = await page.getByRole("heading", { name: "测量数值" }).boundingBox();
    const metadata = await page.getByRole("heading", { name: "测量时间" }).boundingBox();
    expect(metadata!.x).toBeGreaterThan(values!.x + values!.width);
  }
  await page.getByRole("button", { name: "补录旧记录" }).click();
  await expect(page.getByRole("button", { name: "保存记录" })).toBeInViewport({ ratio: 1 });
  await page.setViewportSize({ width: 1600, height: 900 });
  const panel = (await page.locator(".indicator-panel").boundingBox())!;
  const save = (await page.getByRole("button", { name: "保存记录" }).boundingBox())!;
  expect(1600 - (panel.x + panel.width)).toBeLessThanOrEqual(36);
  expect(900 - (panel.y + panel.height)).toBeLessThanOrEqual(24);
  expect(900 - (save.y + save.height)).toBeLessThanOrEqual(110);
  expect(await page.evaluate(() => document.documentElement.scrollHeight)).toBeLessThanOrEqual(900);
  await page.setViewportSize({ width: 375, height: 720 });
  await expect(page.getByRole("button", { name: "保存记录" })).toBeVisible();
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
});

test("快捷录入分别处理当前和历史资料，血糖血脂不默认替用户选择条件", async ({ page }) => {
  await loginSynthetic(page.request, "USER");
  await page.goto("/patient");
  const save = page.getByRole("button", { name: "保存记录" });
  const age = page.getByLabel("测量时年龄");
  const pregnancy = page.getByLabel("测量时是否处于妊娠期");
  const condition = page.locator("select").filter({ has: page.getByRole("option", { name: "请选择实际测量条件" }) });
  const captures: unknown[] = [];
  page.on("request", req => {
    if (req.url().endsWith("/api/indicators") && req.method() === "POST") captures.push(req.postDataJSON());
  });
  await expect(age).toHaveValue("");
  await expect(pregnancy).toHaveValue("");
  await expect(page.getByRole("button", { name: "刚刚测量" })).toHaveAttribute("aria-pressed", "true");
  await page.getByLabel("收缩压", { exact: true }).fill("125");
  await page.getByLabel("舒张压", { exact: true }).fill("79");
  await save.click();
  await expect(page.locator(".indicator-panel").getByRole("alert")).toContainText("尚未保存");
  expect(captures).toHaveLength(0);
  await age.fill("22");
  await pregnancy.selectOption("NO");
  await save.click();
  await expect(page.getByRole("heading", { name: "指标已保存" })).toBeVisible();
  await page.getByRole("button", { name: "继续录入" }).click();
  await expect(page.getByLabel("收缩压", { exact: true })).toHaveValue("");
  await expect(age).toBeHidden();
  await expect(page.getByText("22 岁 · 未处于妊娠期")).toBeVisible();

  await page.getByRole("button", { name: "血糖", exact: true }).click();
  await expect(condition).toHaveValue("");
  await page.getByLabel("血糖", { exact: true }).fill("5.6");
  await save.click();
  await expect(page.getByText("请按实际情况选择测量条件。")).toBeVisible();
  expect(captures).toHaveLength(1);
  await condition.selectOption("POST_MEAL");
  await page.getByRole("button", { name: "添加糖化血红蛋白", exact: false }).click();
  await expect(page.getByLabel("糖化血红蛋白（可选）")).toBeVisible();
  await page.getByRole("button", { name: "补录旧记录" }).click();
  await expect(age).toHaveValue("");
  await expect(pregnancy).toHaveValue("");
  await age.fill("20");
  await pregnancy.selectOption("YES");
  await page.getByLabel("选择测量时间").fill("2025-05-02T08:40");
  await save.click();
  await expect(page.getByRole("heading", { name: "指标已保存" })).toBeVisible();
  expect(captures[1]).toMatchObject({ ageYears: 20, pregnant: true, context: "POST_MEAL", measuredAt: "2025-05-02T08:40" });
  await page.getByRole("button", { name: "继续录入" }).click();
  await expect(page.getByText("22 岁 · 未处于妊娠期")).toBeVisible();

  await page.getByRole("button", { name: "血脂", exact: true }).click();
  await expect(condition).toHaveValue("");
  await condition.selectOption("NON_FASTING");
  await page.getByLabel("总胆固醇", { exact: true }).fill("4.5");
  await save.click();
  await expect(page.getByRole("heading", { name: "指标已保存" })).toBeVisible();
  expect(captures[2]).toMatchObject({ ageYears: 22, pregnant: false, context: "NON_FASTING" });
  expect((await api<{ id: number }[]>(page.request, "/api/reports"))).toEqual([]);
});

test("生成报告出错可重试同一条记录，不会重新录入", async ({ page }) => {
  await loginSynthetic(page.request, "USER");
  await page.goto("/patient");
  let saved = 0;
  const entriesForReport: string[] = [];
  page.on("request", req => {
    if (req.url().endsWith("/api/indicators") && req.method() === "POST") saved++;
    if (req.url().endsWith("/api/reports") && req.method() === "POST") entriesForReport.push(req.postDataJSON().entryId);
  });
  await page.route("**/api/reports", route => route.request().method() === "POST"
    ? route.fulfill({ status: 502, json: { message: "模拟生成失败" } })
    : route.continue(), { times: 1 });
  await page.getByLabel("收缩压", { exact: true }).fill("121");
  await page.getByLabel("舒张压", { exact: true }).fill("81");
  await page.getByLabel("测量时年龄").fill("26");
  await page.getByLabel("测量时是否处于妊娠期").selectOption("NO");
  await page.getByRole("button", { name: "保存记录" }).click();
  const generate = page.getByRole("button", { name: "生成报告", exact: true });
  await generate.click();
  await expect(page.locator(".indicator-panel").getByRole("alert")).toContainText("指标已保存，报告未能打开");
  await expect(page.getByRole("heading", { name: "指标已保存" })).toBeVisible();
  await generate.click();
  await expect(page.locator(".archive-row")).toHaveCount(1);
  expect(saved).toBe(1);
  expect(entriesForReport).toHaveLength(2);
  expect(entriesForReport[1]).toBe(entriesForReport[0]);
});

test("受控工具助手显示来源与历史边界，核对前不可复制且不提交咨询", async ({ page }) => {
  await loginSynthetic(page.request, "USER");
  const date = "2025-11-02T10:00";
  await reading(page.request, "2025-11-01T10:00", "HOME", 118, 76);
  const known = await generateReport(page.request, await reading(page.request, date, "HOME", 126, 78));
  const unknownEntry = await api<{ entryId: string }>(page.request, "/api/indicators", "POST", {
    category: "BP", measuredAt: "2025-11-03T10:00", ageYears: 22, pregnant: false,
    values: { systolic_bp: { value: 128, unit: "mmHg" }, diastolic_bp: { value: 80, unit: "mmHg" } },
  });
  const unknown = await generateReport(page.request, unknownEntry.entryId);
  await page.goto("/patient?view=reports");
  await selectReport(page, known);
  const tools = page.getByRole("region", { name: "咨询工具助手" });
  const generate = tools.getByRole("button", { name: "生成咨询准备清单" });
  const copy = tools.getByRole("button", { name: "复制已核对清单" });
  await expect(tools.getByRole("checkbox", { name: /允许模型选择工具/ })).not.toBeChecked();
  await generate.click();
  await expect(tools).toContainText("本地计划");
  await tools.getByText("查看执行步骤和资料来源").click();
  await expect(tools.getByText(/资料库版本/)).toBeVisible();
  await expect(tools.getByRole("link", { name: /·/ }).first()).toBeVisible();
  await expect(copy).toBeDisabled();
  await tools.getByRole("checkbox", { name: "我已核对这份清单" }).check();
  await page.evaluate(() => {
    Object.defineProperty(navigator, "clipboard", { value: {
      writeText: async (text: string) => sessionStorage.setItem("test-clipboard", text),
    } });
  });
  await copy.click();
  await expect(tools.getByRole("status")).toHaveText("已复制清单，未发送给医生。");
  expect(await page.evaluate(() => sessionStorage.getItem("test-clipboard"))).toContain("想请医生看看本次血压报告");
  expect(await api<unknown[]>(page.request, "/api/consultations")).toEqual([]);

  await tools.getByRole("combobox", { name: "整理重点" }).selectOption("RECORDS");
  await expect(copy).toHaveCount(0);
  await generate.click();
  await tools.getByText("查看执行步骤和资料来源").click();
  await expect(tools.getByText(/找到一次更早的同场景记录/)).toBeVisible();
  await expect(tools.getByText(/118\/76 mmHg/)).toBeVisible();
  await selectReport(page, unknown);
  await expect(copy).toHaveCount(0);
  await tools.getByRole("combobox", { name: "整理重点" }).selectOption("RECORDS");
  await generate.click();
  await tools.getByText("查看执行步骤和资料来源").click();
  await expect(tools.getByText(/本次报告未记录测量场景，不做同条件比较/)).toBeVisible();
  await expect(tools.getByText(/118\/76 mmHg/)).toHaveCount(0);
});

test("简化血压录入后仍可生成报告，咨询准备暂停刷新、审核与修改", async ({ page }) => {
  await loginSynthetic(page.request, "USER");
  await page.goto("/patient");
  await page.getByRole("button", { name: "血糖", exact: true }).click();
  await expect(page.getByRole("combobox", { name: "测量条件", exact: true })).toHaveValue("");
  await page.getByRole("button", { name: "血压", exact: true }).click();
  await expect(page.getByRole("combobox", { name: "测量条件", exact: true })).toHaveCount(0);
  await page.getByLabel("收缩压", { exact: true }).fill("128");
  await page.getByLabel("舒张压", { exact: true }).fill("78");
  await page.getByLabel("测量时年龄").fill("22");
  await page.getByLabel("测量时是否处于妊娠期").selectOption("NO");
  const saved = page.waitForResponse(r => r.url().endsWith("/api/indicators") && r.request().method() === "POST");
  await page.getByRole("button", { name: "保存记录" }).click();
  const response = await saved;
  expect(response.ok()).toBe(true);
  expect(response.request().postDataJSON()).not.toHaveProperty("context");
  const generated = page.waitForResponse(r => r.url().endsWith("/api/reports") && r.request().method() === "POST");
  await page.getByRole("button", { name: "生成报告", exact: true }).click();
  const generatedResponse = await generated;
  expect(generatedResponse.ok()).toBe(true);
  const reportId = (await generatedResponse.json()).id;
  await selectReport(page, reportId);
  await expect(assistant(page)).toContainText("测量场景未记录");
  const flow = page.getByRole("region", { name: "可恢复的咨询准备" });
  await flow.getByRole("button", { name: "开始或继续准备" }).click();
  await expect(flow).toContainText("待确认重点");
  await expect(flow.getByLabel(/静坐|姿势/)).toHaveCount(0);
  await flow.getByRole("button", { name: "保存咨询重点" }).click();
  await flow.getByRole("button", { name: "暂停准备任务" }).click();
  await expect(flow).toContainText("已暂停");
  await page.reload();
  await selectReport(page, reportId);
  await expect(flow).toContainText("已暂停");
  await flow.getByRole("button", { name: "恢复准备任务" }).click();
  await flow.getByRole("button", { name: "检索资料并生成准备草稿" }).click();
  await expect(flow).toContainText("bp-basics-2026-11-19-v1");
  await flow.getByRole("button", { name: "确认已审核准备草稿" }).click();
  await expect(flow).toContainText("已审核，尚未发送");
  await flow.getByRole("combobox", { name: "这次最想向医生确认什么？" }).selectOption("RECORDS");
  await flow.getByRole("button", { name: "保存咨询重点" }).click();
  await expect(flow.getByRole("heading", { name: "准备草稿", exact: true })).toHaveCount(0);
  await expect(flow).toContainText("待生成");
  expect(await api<unknown[]>(page.request, "/api/consultations")).toHaveLength(0);
  page.once("dialog", dialog => dialog.accept());
  await flow.getByRole("button", { name: "取消准备任务" }).click();
  await expect(flow).toContainText("已取消");
});

test("血压知识解释引用来源，切换报告不保留内容且无重复 key", async ({ page }, info) => {
  const duplicateKeys: string[] = [];
  page.on("console", message => {
    if (/two children with the same key/i.test(message.text())) duplicateKeys.push(message.text());
  });
  await loginSynthetic(page.request, "USER");
  const first = await generateReport(page.request, await reading(page.request, "2026-01-04T09:00:00", "HOME", 121, 76));
  const second = await generateReport(page.request, await reading(page.request, "2026-01-05T09:00:00", "CLINIC", 129, 77));
  await page.goto("/patient?view=reports");
  await selectReport(page, first);
  const panel = page.getByRole("region", { name: "带来源的知识解释" });
  const field = panel.getByRole("textbox", { name: "输入知识问题" });
  const ask = panel.getByRole("button", { name: "查找资料并解释" });
  await panel.getByRole("button", { name: "为什么这两次记录不能直接比较？" }).click();
  await expect(assistant(page)).toBeVisible();
  expect(duplicateKeys).toEqual([]);
  await ask.click();
  await expect(panel.getByRole("link", { name: /CDC/ })).toHaveAttribute("href", /^https:\/\/www\.cdc\.gov\//);
  await expect(panel.getByRole("link", { name: /AHA/ })).toHaveAttribute("href", /^https:\/\/www\.heart\.org\//);
  await expect(panel).toContainText("bp-basics-2026-11-19-v1");
  await panel.screenshot({ path: info.outputPath("source-backed-explanation.png") });
  await field.fill("为什么要记录测量条件，我需要停药吗？");
  await ask.click();
  await expect(panel).toContainText("资料没有覆盖这个问法");
  await expect(panel.getByRole("link")).toHaveCount(0);
  await selectReport(page, second);
  await expect(field).toHaveValue("");
  await expect(panel).not.toContainText("资料没有覆盖这个问法");
  await panel.getByRole("button", { name: "为什么要记录测量条件？" }).click();
  await page.route("**/assistant/knowledge", route => route.request().method() === "POST" ? route.abort() : route.continue());
  await ask.click();
  await expect(panel.getByRole("alert")).toContainText("暂时无法查询资料");
  await page.unroute("**/assistant/knowledge");
  await ask.click();
  await expect(panel.getByRole("link", { name: /CDC/ })).toBeVisible();
  await expect(panel.getByRole("alert")).toHaveCount(0);
  expect(duplicateKeys).toEqual([]);
});
function fillButton(page: Page) { return assistant(page).getByRole("button", { name: "填入咨询草稿", exact: true }); }

async function selectDoctorInUI(page: Page, doctorEmail: string) {
  await page.getByLabel("查找医生").fill(doctorEmail);
  await page.locator(".doctor-option").filter({ hasText: doctorEmail }).click();
  await expect(questionInput(page)).toBeVisible();
}

async function stopTestShares(client: APIRequestContext, reportId: number) {
  if (!reportId) return;
  const items = await api<{ id: number; reportId: number; shareStatus?: string }[]>(client, "/api/consultations");
  for (const item of items.filter(row => row.reportId === reportId && row.shareStatus === "SHARED")) {
    await api(client, `/api/consultations/${item.id}/share`, "DELETE");
  }
}

test("快捷咨询收到失败提示后原样重试，已提交请求只产生一条消息", async ({ page, browser }) => {
  const doctor = await browser.newContext();
  let reportId = 0;
  try {
    const doctorEmail = await loginSynthetic(doctor.request, "DOCTOR");
    await loginSynthetic(page.request, "USER");
    reportId = await generateReport(page.request, await reading(page.request, "2026-01-04T09:00:00", "HOME", 124, 78));
    await page.goto("/patient?view=reports");
    const send = page.getByRole("button", { name: "共享本报告并发送" });
    const options = page.getByRole("group", { name: "建议提问" });
    await expect(page.locator('.doctor-option[aria-pressed="true"]')).toHaveCount(0);
    await options.getByRole("button").first().click();
    await expect(send).toBeDisabled();
    await selectDoctorInUI(page, doctorEmail);
    await expect(send).toBeEnabled();
    expect(await api<unknown[]>(page.request, "/api/consultations")).toEqual([]);
    expect((await doctor.request.get(`${apiBase}/api/reports/${reportId}`)).status()).toBe(404);

    let submissionKey: string | undefined;
    const endpoint = "**/api/consultations/share-and-send";
    await page.route(endpoint, async route => {
      if (route.request().method() !== "POST") return route.continue();
      submissionKey = route.request().postDataJSON().submissionKey;
      const committed = await route.fetch();
      expect(committed.status()).toBe(201);
      await route.fulfill({
        status: 502,
        headers: { "Access-Control-Allow-Origin": new URL(page.url()).origin, "Access-Control-Allow-Credentials": "true" },
        json: { message: "模拟响应丢失" },
      });
    });
    await send.click();
    await expect(page.locator(".consultation-area").getByRole("alert")).toContainText("模拟响应丢失");
    await page.unroute(endpoint);
    const retry = page.waitForRequest(request => request.url().endsWith("/consultations/share-and-send") && request.method() === "POST");
    await send.click();
    expect((await retry).postDataJSON().submissionKey).toBe(submissionKey);
    await expect(page).toHaveURL(/\/patient\/messages\?conversation=\d+$/);
    await expect(page.locator(".chat-bubble")).toHaveCount(1);
    expect(await api<unknown[]>(page.request, "/api/consultations")).toHaveLength(1);
    expect((await doctor.request.get(`${apiBase}/api/reports/${reportId}`)).status()).toBe(200);
  } finally {
    try { await stopTestShares(page.request, reportId); }
    finally { await doctor.close(); }
  }
});

test("报告事实与模板草稿：可编辑和选医生，最后一次点击共享并发送", async ({ page, browser }) => {
  const doctor = await browser.newContext();
  let reportId = 0;
  try {
    const doctorEmail = await loginSynthetic(doctor.request, "DOCTOR");
    await loginSynthetic(page.request, "USER");
    const client = page.request;
    await reading(client, "2026-01-02T09:00:00", "HOME", 122.25, 78);
    await reading(client, "2026-01-03T09:00:00", "CLINIC", 170, 95);
    reportId = await generateReport(client, await reading(client, "2026-01-05T09:00:00", "HOME", 129.5001, 76));
    await reading(client, "2026-01-07T09:00:00", "HOME", 155, 92);
    await page.goto("/patient?view=reports");
    await selectReport(page, reportId);
    const panel = assistant(page);
    for (const value of ["129.5001", "76", "122.25", "78", "+7.2501", "-2"]) {
      await expect(panel.getByText(value, { exact: true })).toBeVisible();
    }

    await generateButton(page).click();
    await expect(panel.getByText("本地模板 · 未调用 AI", { exact: true })).toBeVisible();
    await expect(draftInput(page)).not.toHaveValue("");
    const edited = "您好，请帮我核对两次居家记录的测量条件。";
    await draftInput(page).fill(edited);
    await expect(fillButton(page)).toBeEnabled();
    await expect(questionInput(page)).toHaveValue("");
    await expect(page.getByRole("button", { name: "共享本报告并发送" })).toBeDisabled();
    expect(await api<unknown[]>(client, `/api/reports/${reportId}/grants`)).toHaveLength(0);
    expect(await api<unknown[]>(client, "/api/consultations")).toHaveLength(0);

    await selectDoctorInUI(page, doctorEmail);
    await expect(draftInput(page)).toHaveValue(edited);
    await fillButton(page).click();
    await expect(questionInput(page)).toHaveValue(edited);
    const manual = "我已经写好的问题。";
    await questionInput(page).fill(manual);
    await fillButton(page).click();
    await expect(questionInput(page)).toHaveValue(manual);
    await panel.getByRole("button", { name: "追加到咨询问题", exact: true }).click();
    await expect(questionInput(page)).toHaveValue(new RegExp(`^${manual}\\s+${edited}$`));
    await fillButton(page).click();
    await expect(questionInput(page)).toHaveValue(new RegExp(`^${manual}\\s+${edited}$`));
    await panel.getByRole("button", { name: "替换咨询问题", exact: true }).click();
    await expect(questionInput(page)).toHaveValue(edited);

    expect(await api<unknown[]>(client, "/api/consultations")).toHaveLength(0);
    expect(await api<unknown[]>(doctor.request, "/api/doctor/consultations")).toHaveLength(0);
    await expect(page.getByText(`发送时仅共享报告 #${reportId} 和上方问题，不会共享历史报告。`)).toBeVisible();
    await page.getByRole("button", { name: "共享本报告并发送" }).click();
    await expect(page).toHaveURL(/\/patient\/messages\?conversation=\d+$/);
    await expect(page.locator(".chat-bubble").first()).toHaveText(edited);
    const doctorHome = await doctor.newPage();
    await doctorHome.goto("/doctor");
    await expect(doctorHome.locator(`.report-list > article[data-report-id="${reportId}"] .doctor-request`)).toContainText(edited);
  } finally {
    try { await stopTestShares(page.request, reportId); }
    finally { await doctor.close(); }
  }
});

test("草稿请求失败不影响手写内容或报告事实，重试可以恢复", async ({ page, browser }) => {
  const doctor = await browser.newContext();
  let reportId = 0;
  try {
    const doctorEmail = await loginSynthetic(doctor.request, "DOCTOR");
    await loginSynthetic(page.request, "USER");
    reportId = await generateReport(page.request, await reading(page.request, "2026-01-05T09:00:00", "HOME", 125, 79));
    await page.goto("/patient?view=reports");
    await selectReport(page, reportId);
    await selectDoctorInUI(page, doctorEmail);
    const manual = "手写的咨询问题，不应被重试覆盖。";
    await questionInput(page).fill(manual);
    const route = `**/api/reports/${reportId}/assistant`;
    await page.route(route, intercepted => intercepted.abort("connectionreset"));
    await generateButton(page).click();
    await expect(assistant(page).getByRole("alert")).toContainText("暂时无法生成咨询草稿");
    await expect(assistant(page).getByText("125", { exact: true })).toBeVisible();
    await expect(questionInput(page)).toHaveValue(manual);
    await page.unroute(route);
    await generateButton(page).click();
    await expect(draftInput(page)).not.toHaveValue("");
    await expect(questionInput(page)).toHaveValue(manual);
    expect(await api<unknown[]>(page.request, "/api/consultations")).toHaveLength(0);
  } finally {
    try { await stopTestShares(page.request, reportId); }
    finally { await doctor.close(); }
  }
});

test("切换报告后不会显示前一份报告迟到的草稿", async ({ page }) => {
  await loginSynthetic(page.request, "USER");
  const old = await generateReport(page.request, await reading(page.request, "2026-01-03T09:00:00", "HOME", 141, 81));
  const next = await generateReport(page.request, await reading(page.request, "2026-01-05T09:00:00", "CLINIC", 121, 71));
  await page.goto("/patient?view=reports");
  await selectReport(page, old);

  let allowReply!: () => void;
  let responseReady = false;
  let markFinished!: () => void;
  const replyGate = new Promise<void>(resolve => { allowReply = resolve; });
  const finished = new Promise<void>(resolve => { markFinished = resolve; });
  const oldEndpoint = `**/api/reports/${old}/assistant`;
  await page.route(oldEndpoint, async route => {
    try {
      const response = await route.fetch();
      expect(response.ok()).toBe(true);
      responseReady = true;
      await replyGate;
      // The browser may cancel the request on report switch; otherwise deliver it late.
      await route.fulfill({ response }).catch(() => undefined);
    } finally { markFinished(); }
  });
  try {
    await generateButton(page).click();
    await expect.poll(() => responseReady).toBe(true);
    await selectReport(page, next);
    await expect(assistant(page).getByText("121", { exact: true })).toBeVisible();
    await expect(assistant(page).getByText("没有可比较的同条件历史记录，仅展示本次报告。", { exact: true })).toBeVisible();
    allowReply();
    await finished;
    await expect(draftInput(page)).toHaveCount(0);
    await expect(assistant(page).getByText("141", { exact: true })).toHaveCount(0);
    await generateButton(page).click();
    await expect(draftInput(page)).not.toHaveValue("");
  } finally {
    allowReply();
    await page.unrouteAll({ behavior: "ignoreErrors" });
  }
});
