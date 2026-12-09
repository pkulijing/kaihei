import assert from "node:assert/strict";
import { chromium } from "playwright-core";

const [url] = process.argv.slice(2);
if (!url) throw new Error("Usage: npm test -- <room-url>");
const browser = await chromium.launch({
  executablePath: process.env.CHROME_EXECUTABLE,
  channel: process.env.CHROME_EXECUTABLE ? undefined : "chrome",
  args: ["--no-proxy-server"],
});
const message = "Browser verification";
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
  await first.getByRole("textbox", { name: "消息" }).fill(message);
  await first.getByRole("button", { name: "发送 ↑" }).click();
  await second.getByText(message, { exact: true }).last().waitFor();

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
} finally {
  await browser.close();
}
