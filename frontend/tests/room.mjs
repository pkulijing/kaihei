import assert from "node:assert/strict";
import { chromium } from "playwright-core";

const [url] = process.argv.slice(2);
if (!url) throw new Error("Usage: npm test -- <room-url>");
const browser = await chromium.launch({
  executablePath: process.env.CHROME_EXECUTABLE,
  channel: process.env.CHROME_EXECUTABLE ? undefined : "chrome",
  args: ["--no-proxy-server"],
});
const message = `Browser verification ${Date.now()}`;
const filename = "示例.png";
const png = Buffer.from(
  "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+X1xkAAAAASUVORK5CYII=",
  "base64",
);

try {
  const first = await browser.newPage();
  const second = await browser.newPage();
  for (const page of [first, second]) {
    const response = await page.goto(url, { timeout: 8000 });
    assert.equal(response.status(), 200);
    await page.getByRole("log").waitFor({ timeout: 5000 });
  }
  const releases = "https://github.com/pkulijing/kaihei/releases";
  await first.context().route(releases, (route) => route.fulfill({ body: "GitHub Releases" }));
  const downloadLink = first.getByRole("link", { name: "下载 APK" });
  await downloadLink.waitFor({ timeout: 3000 });
  const popup = first.waitForEvent("popup", { timeout: 5000 });
  await downloadLink.click();
  const releasesPage = await popup;
  await releasesPage.waitForURL(releases);
  await first.getByRole("log").waitFor();
  await releasesPage.close();
  for (const [colorScheme, background] of [
    ["light", "rgb(244, 244, 246)"],
    ["dark", "rgb(16, 16, 18)"],
  ]) {
    await first.emulateMedia({ colorScheme });
    await first.waitForFunction(
      (expected) => getComputedStyle(document.documentElement).backgroundColor === expected,
      background,
    );
  }
  const priorText = `Before nickname change ${Date.now()}`;
  await first.getByRole("textbox", { name: "消息" }).fill(priorText);
  await first.getByRole("button", { name: "发送 ↑" }).click();
  const priorMessage = second.getByRole("article").filter({ hasText: priorText });
  await priorMessage.waitFor();
  assert.match(await priorMessage.textContent(), /^访客 /);

  await first.getByRole("button", { name: "改昵称" }).click();
  await first.getByLabel("昵称", { exact: true }).fill("Mac 访客");
  await first.getByRole("button", { name: "保存" }).click();
  await first.getByText("Mac 访客", { exact: true }).waitFor();
  await priorMessage.filter({ hasText: "Mac 访客" }).waitFor();
  await second.reload();
  await priorMessage.filter({ hasText: "Mac 访客" }).waitFor();
  await first.reload();
  await first.getByText("Mac 访客", { exact: true }).waitFor();
  await first.getByRole("textbox", { name: "消息" }).fill(message);
  await first.getByRole("button", { name: "发送 ↑" }).click();
  const renamedMessage = second.getByRole("article").filter({ hasText: message });
  await renamedMessage.waitFor();
  assert.match(await renamedMessage.textContent(), /^Mac 访客/);

  await second
    .locator('input[type="file"]')
    .setInputFiles({ name: filename, mimeType: "image/png", buffer: png });
  const image = first.getByRole("img", { name: filename }).last();
  await image.waitFor();
  await first.waitForFunction(
    (name) => [...document.images].some((item) => item.alt === name && item.naturalWidth > 0),
    filename,
  );
  const download = first.waitForEvent("download");
  await first
    .getByRole("link", { name: /示例\.png/ })
    .last()
    .click();
  const attachment = await download;
  assert.equal(attachment.suggestedFilename(), filename);
  const stream = await attachment.createReadStream();
  const chunks = [];
  for await (const chunk of stream) chunks.push(chunk);
  assert.deepEqual(Buffer.concat(chunks), png);
  console.log("Room renders, exchanges messages, previews images and downloads matching bytes");

  let receiveSend;
  const pendingSend = new Promise((resolve) => {
    receiveSend = resolve;
  });
  await first.route("**/api/messages", (route) => receiveSend(route), { times: 1 });
  const composer = first.getByRole("textbox", { name: "消息" });
  await composer.fill("First draft");
  await first.getByRole("button", { name: "发送 ↑" }).click();
  const heldSend = await pendingSend;
  await composer.fill("Next draft");
  await heldSend.continue();
  await second.getByText("First draft", { exact: true }).last().waitFor();
  assert.equal(await composer.inputValue(), "Next draft");

  let receivePoll;
  const pendingPoll = new Promise((resolve) => {
    receivePoll = resolve;
  });
  await first.route("**/api/messages?*", (route) => receivePoll(route));
  const heldPoll = await pendingPoll;
  const cancelledPoll = first.waitForEvent("requestfailed", (r) => r === heldPoll.request());
  await first.getByRole("button", { name: "离开" }).click();
  await cancelledPoll;
  await first.unroute("**/api/messages?*");
  await first.getByRole("button", { name: "重新加入" }).click();
  await first.getByRole("log").waitFor({ timeout: 5000 });

  let receiveUpload;
  const pendingUpload = new Promise((resolve) => {
    receiveUpload = resolve;
  });
  await first.route("**/api/files", (route) => receiveUpload(route));
  await first.locator('input[type="file"]').setInputFiles({
    name: "cancel.txt",
    mimeType: "text/plain",
    buffer: Buffer.from("cancel"),
  });
  const heldUpload = await pendingUpload;
  const cancelledUpload = first.waitForEvent("requestfailed", (r) => r === heldUpload.request());
  await first.route("**/api/messages?*", (route) =>
    route.fulfill({
      status: 401,
      json: { error: "session expired" },
    }),
  );
  await first.getByText("连接已失效，请重新加入房间").waitFor();
  await cancelledUpload;
  await second.getByRole("button", { name: "离开" }).click();
  console.log("Leaving cancels the pending poll and expiration cancels the pending upload");

  const third = await browser.newPage();
  await third.goto(url, { timeout: 8000 });
  await third.getByRole("log").waitFor();
  let receiveRename;
  const pendingRename = new Promise((resolve) => {
    receiveRename = resolve;
  });
  await third.route(
    "**/api/session",
    async (route) => {
      const response = await route.fetch();
      receiveRename({ route, response });
    },
    { times: 1 },
  );
  await third.getByRole("button", { name: "改昵称" }).click();
  await third.getByLabel("昵称", { exact: true }).fill("过期会话昵称");
  await third.getByRole("button", { name: "保存" }).click();
  const oldRename = await pendingRename;
  assert.equal(oldRename.response.status(), 200);
  const leaveResponse = await third
    .context()
    .request.post(new URL("/api/leave", url).href, { data: {} });
  assert.equal(leaveResponse.status(), 200);
  await third.getByRole("button", { name: "重新加入" }).click();
  await third.getByRole("log").waitFor();
  await oldRename.route.fulfill({ response: oldRename.response });
  await third.evaluate(
    () => new Promise((done) => requestAnimationFrame(() => requestAnimationFrame(done))),
  );
  assert.equal(await third.getByText("过期会话昵称", { exact: true }).count(), 0);

  await third.route(
    "**/api/files",
    (route) => route.fulfill({ status: 507, json: { error: "房主手机剩余空间不足" } }),
    { times: 1 },
  );
  await third.locator('input[type="file"]').setInputFiles({
    name: "disk-full.bin",
    mimeType: "application/octet-stream",
    buffer: Buffer.from("data"),
  });
  await third
    .getByRole("alert")
    .filter({ hasText: "disk-full.bin：房主手机剩余空间不足" })
    .waitFor();
} finally {
  await browser.close();
}
