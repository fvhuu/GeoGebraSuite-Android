"""端到端验证 GeoGebra 计算器套件离线移植版的增强脚本与页面行为。

用 mock 的 window.GeoGebraApp 模拟 Android WebBridge，用本地 HTTP 服务模拟
https://appassets.androidplatform.net/ → APK assets/suite/ 的映射，并删除
window.showSaveFilePicker（Android WebView 没有该 API）以走真实离线分支。

验证项：
  1. ggbApplet 离线就绪（仅请求本地资源，0 外网请求）
  2. 「本地保存」→ window.ggbExportFile(blob:...) → 桥分块保存 .ggb（PK 魔数、内容可被 setBase64 还原）
  3. 「导出图片 → 下载」→ window.ggbExportFile(data:...) → 桥保存 PNG（PNG 魔数）
  4. 「打印」→ printPage()
  5. 「打开」→ 被拦截为 GeoGebraApp.openFilePicker()，不再弹出在线资源搜索
  6. 在线入口已隐藏：顶栏 分发/登录/分享；主菜单 在线保存/分享/下载/登录
  7. 模拟 Kotlin applyPendingOpenFile 的 setBase64 脚本 -> 对象成功加载
  8. 手机竖屏 / 平板横屏 两种视口截图
"""
import asyncio
import base64
import json
import subprocess
import sys
import time
from pathlib import Path

from playwright.async_api import async_playwright

ROOT = Path(__file__).resolve().parents[1]
ASSETS = ROOT / "app/src/main/assets"
ENHANCE_JS = (ASSETS / "ggb_suite_enhance.js").read_text(encoding="utf-8")
SUITE_DIR = ASSETS / "suite"
PORT = 8778
BASE = f"http://127.0.0.1:{PORT}"

INIT_JS = "try { delete window.showSaveFilePicker; } catch (e) {}"

MOCK_BRIDGE = r"""
(() => {
  window.__saved = [];
  window.__toasts = [];
  window.__printCalled = 0;
  window.__openPickerCalled = 0;
  window.__ext = [];
  window.__sessions = {};
  window.GeoGebraApp = {
    beginSave(id, name, mime) { window.__sessions[id] = { name, mime, chunks: [] }; },
    appendChunk(id, chunk) { if (window.__sessions[id]) window.__sessions[id].chunks.push(chunk); },
    finishSave(id) {
      const s = window.__sessions[id]; if (!s) return;
      window.__saved.push({ id, name: s.name, mime: s.mime, b64: s.chunks.join(''), chunks: s.chunks.length });
      delete window.__sessions[id];
    },
    toast(m) { window.__toasts.push(String(m)); },
    printPage() { window.__printCalled++; },
    openFilePicker() { window.__openPickerCalled++; },
    openExternal(u) { window.__ext.push(String(u)); }
  };
})();
"""


async def run_viewport(tag, width, height, dpr, mobile, shot_path=None):
    """完整流程验证（默认在手机视口执行）。返回结果字典。"""
    out = {"tag": tag}
    if True:
        async with async_playwright() as p:
            browser = await p.chromium.launch(
                executable_path="/usr/local/bin/chromium", headless=True,
                args=["--no-sandbox", "--use-gl=swiftshader", "--enable-unsafe-swiftshader"])
            ctx = await browser.new_context(
                viewport={"width": width, "height": height}, device_scale_factor=dpr,
                is_mobile=mobile, has_touch=mobile, accept_downloads=True, locale="zh-CN",
                user_agent=("Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) "
                            "Chrome/130.0.0.0 Mobile Safari/537.36 GeoGebraSuiteAndroid/6.0.940.0"))
            await ctx.add_init_script(INIT_JS)
            page = await ctx.new_page()
            reqs, blocked, downloads, errs = [], [], [], []

            async def route(r):
                u = r.request.url
                if u.startswith(BASE) or u.startswith("blob:") or u.startswith("data:"):
                    await r.continue_()
                else:
                    blocked.append(u)
                    await r.abort()

            await ctx.route("**/*", route)
            page.on("request", lambda r: reqs.append(r.url))
            page.on("download", lambda d: downloads.append(d.suggested_filename))
            page.on("pageerror", lambda e: errs.append("PAGEERR " + str(e)[:200]))
            page.on("console", lambda m: errs.append("CONSOLE " + m.text[:200]) if m.type == "error" else None)

            t0 = time.time()
            await page.goto(BASE + "/suite.html?lang=zh_CN", wait_until="domcontentloaded", timeout=60000)
            await page.wait_for_function(
                "() => window.ggbApplet && typeof window.ggbApplet.evalCommand === 'function'", timeout=60000)
            out["ready_s"] = round(time.time() - t0, 2)
            await page.wait_for_timeout(1000)

            await page.evaluate(MOCK_BRIDGE)
            await page.evaluate(ENHANCE_JS)
            await page.evaluate("() => { ggbApplet.evalCommand('A=(1,2)'); ggbApplet.evalCommand('f(x)=x^2'); }")
            await page.wait_for_timeout(500)
            if shot_path and tag != "phone":
                await page.screenshot(path=str(shot_path))

            async def open_menu():
                await page.locator('button[aria-label="主菜单"]').first.click()
                await page.wait_for_timeout(650)

            async def click_item(text):
                await page.locator("li.gwt-MenuItem", has_text=text).first.click()
                await page.wait_for_timeout(900)

            # ---- 6a. 顶栏在线按钮隐藏 ----
            top = await page.evaluate("""() => ['assignButton','signInTextID','signInIconID','shareButton'].map(id => {
                const el = document.getElementById(id);
                return { id, exists: !!el, display: el ? getComputedStyle(el).display : null };
            })""")
            out["top_online_buttons"] = top

            # ---- 1. 本地保存 ----
            await open_menu()
            menu_items = await page.evaluate("""() => [...document.querySelectorAll('li.gwt-MenuItem')].map(li => {
                const s = getComputedStyle(li);
                return { text: (li.textContent || '').trim(), visible: s.display !== 'none' && s.visibility !== 'hidden' };
            })""")
            out["menu_items"] = menu_items
            if shot_path and tag == "phone":
                await page.screenshot(path=str(shot_path))
            await click_item("本地保存")
            await page.wait_for_timeout(1500)
            saved = await page.evaluate("() => window.__saved.map(s => ({name:s.name, mime:s.mime, chunks:s.chunks, len:s.b64.length}))")
            out["save_ggb"] = saved[:1]
            out["save_ggb_bytes"] = None
            if saved:
                b = base64.b64decode(await page.evaluate("() => window.__saved[0].b64"))
                out["save_ggb_bytes"] = len(b)
                out["save_ggb_is_zip"] = b[:2] == b"PK"
                ggb_b64 = await page.evaluate("() => window.__saved[0].b64")
            else:
                out["save_ggb_is_zip"] = False
                ggb_b64 = None

            # ---- 2. 导出图片 -> 下载 ----
            await open_menu()
            await click_item("导出图片")
            await page.wait_for_timeout(500)
            await page.locator('button', has_text="下载").last.click()
            await page.wait_for_timeout(1800)
            saved2 = await page.evaluate("() => window.__saved.slice(1).map(s => ({name:s.name, mime:s.mime, chunks:s.chunks, len:s.b64.length}))")
            out["export_png"] = saved2[:1]
            out["export_png_is_png"] = False
            if saved2:
                pb = base64.b64decode(await page.evaluate("() => window.__saved[1].b64"))
                out["export_png_is_png"] = pb[:8] == b"\x89PNG\r\n\x1a\n"
                out["export_png_bytes"] = len(pb)
            await page.keyboard.press("Escape")
            await page.wait_for_timeout(500)

            # ---- 3. 打印：主菜单「打印」→ 应用内打印预览 → 点对话框「打印」→ printPage() ----
            await open_menu()
            await click_item("打印")
            await page.wait_for_timeout(900)
            try:
                await page.locator('.printPreview button', has_text="打印").last.click(timeout=5000)
            except Exception as e:
                errs.append("PRINT_DIALOG " + str(e)[:120])
            await page.wait_for_timeout(1200)
            out["print_called"] = await page.evaluate("() => window.__printCalled")
            await page.wait_for_timeout(300)

            # ---- 4. 打开 -> openFilePicker（且不触发在线搜索）----
            await open_menu()
            await click_item("打开")
            await page.wait_for_timeout(1200)
            out["open_picker_called"] = await page.evaluate("() => window.__openPickerCalled")
            out["open_blocked_external"] = [u for u in blocked if "geogebra.org" in u or "api-stage" in u]

            # ---- 5. setBase64 打开流程 ----
            if ggb_b64:
                await page.evaluate("() => ggbApplet.newConstruction()")
                await page.wait_for_timeout(500)
                js = """
                (function () {
                  var b64 = "%s";
                  var tries = 0;
                  function tick() {
                    if (window.ggbApplet && window.ggbApplet.setBase64) {
                      try { window.ggbApplet.setBase64(b64); } catch (e) {}
                      return;
                    }
                    if (tries++ < 240) { setTimeout(tick, 500); }
                  }
                  tick();
                })();
                """ % ggb_b64
                await page.evaluate(js)
                await page.wait_for_timeout(2000)
                out["set_base64_restored"] = await page.evaluate(
                    "() => ({A: ggbApplet.exists('A'), f: ggbApplet.exists('f')})")

            out["req_count"] = len(reqs)
            out["blocked"] = sorted(set(blocked))[:10]
            out["downloads"] = downloads
            out["errors"] = errs[:8]
            await browser.close()
    return out


def check(out):
    ok = True
    msgs = []

    def need(cond, msg):
        nonlocal ok
        if not cond:
            ok = False
            msgs.append("FAIL: " + msg)
        else:
            msgs.append("ok  : " + msg)

    need(out.get("ready_s") is not None, "ggbApplet 离线就绪")
    sb = out.get("save_ggb")
    need(sb and sb[0]["name"].endswith(".ggb") and out.get("save_ggb_is_zip") and sb[0]["len"] > 1000,
         "本地保存 → .ggb（PK 魔数，%s 字节）" % out.get("save_ggb_bytes"))
    ex = out.get("export_png")
    need(ex and ex[0]["name"].endswith(".png") and out.get("export_png_is_png") and ex[0]["len"] > 1000,
         "导出图片→下载 → PNG（PNG 魔数，%s 字节）" % out.get("export_png_bytes"))
    need(out.get("print_called", 0) >= 1, "打印 → printPage()")
    need(out.get("open_picker_called", 0) == 1, "打开 → 原生文件选择器")
    need(not out.get("open_blocked_external"), "打开操作不再请求在线资源搜索")
    need(not out.get("blocked"), "全程无外网请求（blocked=%s）" % out.get("blocked"))
    top = out.get("top_online_buttons", [])
    need(len(top) == 4 and all(t["exists"] and t["display"] == "none" for t in top), "顶栏 分发/登录/分享 已隐藏")
    items = out.get("menu_items", [])
    vis = [i["text"] for i in items if i["visible"]]
    hid = [i["text"] for i in items if not i["visible"]]
    need(all(t in hid for t in ["在线保存", "分享", "下载", "登录"]), "主菜单 在线保存/分享/下载/登录 已隐藏（hidden=%s）" % hid)
    need(all(t in vis for t in ["清屏", "打开", "本地保存", "导出图片", "打印", "切换计算器", "设置", "帮助与反馈"]),
         "主菜单离线功能保留（visible=%s）" % vis)
    r = out.get("set_base64_restored") or {}
    need(r.get("A") and r.get("f"), "setBase64 打开 .ggb 成功恢复构造")
    need(not out.get("errors"), "无页面错误（%s）" % out.get("errors"))
    return ok, msgs


async def main():
    shot_dir = ROOT / "tools"
    proc = subprocess.Popen(
        [sys.executable, "-m", "http.server", str(PORT), "--bind", "127.0.0.1", "--directory", str(SUITE_DIR)],
        stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    time.sleep(1.0)
    try:
        out = await run_viewport("phone", 412, 915, 2.625, True, shot_dir / "preview_phone_menu.png")
        print(json.dumps(out, ensure_ascii=False, indent=1))
        ok, msgs = check(out)
        print("\n".join(msgs))

        # 平板视口：验证离线加载与界面截图
        out2 = await run_viewport("tablet", 1280, 800, 1.0, False, shot_dir / "preview_tablet.png")
        await_ok = out2.get("ready_s") is not None and not out2.get("blocked") and not out2.get("errors")
        print("tablet: ready_s=%s blocked=%s errors=%s" % (out2.get("ready_s"), out2.get("blocked"), out2.get("errors")))
        ok = ok and await_ok
    finally:
        proc.terminate()
    print("ALL_OK =", bool(ok))
    sys.exit(0 if ok else 1)


if __name__ == "__main__":
    asyncio.run(main())
