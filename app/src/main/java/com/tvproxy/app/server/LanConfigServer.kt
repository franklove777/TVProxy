package com.tvproxy.app.server

import android.util.Log
import com.tvproxy.app.data.ConfigRepository
import com.tvproxy.app.model.InstalledAppInfo
import com.tvproxy.app.model.SplitTunnelConfig
import com.tvproxy.app.model.SplitTunnelMode
import com.tvproxy.app.vpn.VpnStateHolder
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject

/**
 * 轻量级局域网 HTTP 配置服务（基于 NanoHTTPD，默认监听 0.0.0.0:8080）。
 *
 * 功能：
 * - `GET /`：返回适配手机浏览器的配置与分流管理页面（无外部 CDN 依赖）。
 * - `GET /api/status`：返回当前 TVProxy 内核类型、VPN 状态、分流模式摘要。
 * - `GET /api/config`：读取当前内核配置（Sing-box JSON / Mihomo YAML）。
 * - `POST /api/config`：接收手机端上传的内核配置并触发回调热重载。
 * - `GET /api/apps`：返回 TV 启动时扫描到的非系统应用列表 + 当前分流白名单/黑名单。
 * - `POST /api/split-tunnel`：接收手机端传来的分流模式与包名列表并触发回调热重载。
 */
class LanConfigServer(
    port: Int = DEFAULT_PORT,
    private val configRepository: ConfigRepository,
    private val installedAppsProvider: () -> List<InstalledAppInfo>,
    private val onConfigUpdated: () -> Unit,
    private val onSplitTunnelUpdated: (SplitTunnelConfig) -> Unit
) : NanoHTTPD("0.0.0.0", port) {

    override fun serve(session: IHTTPSession): Response {
        val uri = session.uri ?: "/"
        val method = session.method

        if (method == Method.OPTIONS) {
            return withCors(newFixedLengthResponse(Response.Status.OK, MIME_PLAINTEXT, ""))
        }

        return try {
            val response = when {
                method == Method.GET && uri == "/" -> serveMobileWebUi()
                method == Method.GET && uri == "/api/status" -> handleGetStatus()
                method == Method.GET && uri == "/api/config" -> handleGetConfig()
                method == Method.POST && uri == "/api/config" -> handlePostConfig(session)
                method == Method.GET && uri == "/api/apps" -> handleGetApps()
                method == Method.POST && uri == "/api/split-tunnel" -> handlePostSplitTunnel(session)
                else -> jsonResponse(
                    Response.Status.NOT_FOUND,
                    JSONObject().put("error", "Not Found: $uri")
                )
            }
            withCors(response)
        } catch (e: Exception) {
            Log.e(TAG, "Error serving $method $uri", e)
            withCors(
                jsonResponse(
                    Response.Status.INTERNAL_ERROR,
                    JSONObject().put("error", e.message ?: "Internal server error")
                )
            )
        }
    }

    private fun handleGetStatus(): Response {
        val split = configRepository.splitTunnelConfig.value
        val payload = JSONObject().apply {
            put("coreName", configRepository.coreName)
            put("configFormat", configRepository.configFormat)
            put("vpnState", VpnStateHolder.state.value.name)
            put("vpnMessage", VpnStateHolder.message.value)
            put("splitMode", split.mode.name)
            put("splitPackageCount", split.packages.size)
            put("installedAppCount", installedAppsProvider().size)
        }
        return jsonResponse(Response.Status.OK, payload)
    }

    private fun handleGetConfig(): Response {
        val payload = JSONObject().apply {
            put("coreName", configRepository.coreName)
            put("configFormat", configRepository.configFormat)
            put("config", configRepository.getRawConfig())
        }
        return jsonResponse(Response.Status.OK, payload)
    }

    private fun handlePostConfig(session: IHTTPSession): Response {
        val body = readRequestBody(session)
        if (body.isBlank()) {
            return jsonResponse(
                Response.Status.BAD_REQUEST,
                JSONObject().put("error", "请求体不能为空")
            )
        }

        // 兼容直接 POST 原文（JSON / YAML）或包装格式 {"config": "..."}
        val rawConfig = runCatching {
            val obj = JSONObject(body)
            if (obj.has("config") && obj.get("config") is String) {
                obj.getString("config")
            } else {
                body
            }
        }.getOrElse { body }

        val saveResult = configRepository.saveConfig(rawConfig)
        return saveResult.fold(
            onSuccess = {
                onConfigUpdated()
                jsonResponse(
                    Response.Status.OK,
                    JSONObject()
                        .put("ok", true)
                        .put("message", "${configRepository.coreName} 配置已保存，若代理运行中将自动热重载")
                )
            },
            onFailure = { err ->
                jsonResponse(
                    Response.Status.BAD_REQUEST,
                    JSONObject()
                        .put("ok", false)
                        .put("error", "${configRepository.configFormat.uppercase()} 配置校验失败: ${err.message}")
                )
            }
        )
    }

    private fun handleGetApps(): Response {
        val apps = installedAppsProvider()
        val split = configRepository.splitTunnelConfig.value

        val appsArray = JSONArray().apply {
            apps.forEach { app ->
                put(
                    JSONObject()
                        .put("packageName", app.packageName)
                        .put("label", app.label)
                )
            }
        }
        val selectedArray = JSONArray().apply {
            split.packages.sorted().forEach { put(it) }
        }

        val payload = JSONObject().apply {
            put("mode", split.mode.name)
            put("selectedPackages", selectedArray)
            put("apps", appsArray)
        }
        return jsonResponse(Response.Status.OK, payload)
    }

    private fun handlePostSplitTunnel(session: IHTTPSession): Response {
        val body = readRequestBody(session)
        if (body.isBlank()) {
            return jsonResponse(
                Response.Status.BAD_REQUEST,
                JSONObject().put("error", "分流配置不能为空")
            )
        }

        val obj = JSONObject(body)
        val modeName = obj.optString("mode", SplitTunnelMode.GLOBAL.name).uppercase()
        val mode = runCatching { SplitTunnelMode.valueOf(modeName) }
            .getOrElse {
                return jsonResponse(
                    Response.Status.BAD_REQUEST,
                    JSONObject().put("error", "不支持的分流模式: $modeName（可选 GLOBAL / WHITELIST / BLACKLIST）")
                )
            }

        val pkgArray = obj.optJSONArray("packages") ?: JSONArray()
        val packages = buildSet {
            for (i in 0 until pkgArray.length()) {
                val pkg = pkgArray.optString(i).trim()
                if (pkg.isNotEmpty()) add(pkg)
            }
        }

        val newConfig = SplitTunnelConfig(mode = mode, packages = packages)
        configRepository.saveSplitTunnelConfig(newConfig)
        onSplitTunnelUpdated(newConfig)

        return jsonResponse(
            Response.Status.OK,
            JSONObject()
                .put("ok", true)
                .put("mode", newConfig.mode.name)
                .put("count", newConfig.packages.size)
                .put("message", "分流名单已下发到 TV，若代理运行中将自动重建 TUN")
        )
    }

    private fun readRequestBody(session: IHTTPSession): String {
        val files = HashMap<String, String>()
        session.parseBody(files)
        return files["postData"].orEmpty()
    }

    private fun jsonResponse(status: Response.Status, json: JSONObject): Response {
        return newFixedLengthResponse(status, "application/json; charset=utf-8", json.toString())
    }

    private fun withCors(response: Response): Response {
        response.addHeader("Access-Control-Allow-Origin", "*")
        response.addHeader("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
        response.addHeader("Access-Control-Allow-Headers", "Content-Type")
        return response
    }

    private fun serveMobileWebUi(): Response {
        val html = MOBILE_WEB_HTML
            .replace("__CORE_NAME__", configRepository.coreName)
            .replace("__CONFIG_FORMAT__", configRepository.configFormat)
            .replace("__CONFIG_FORMAT_UPPER__", configRepository.configFormat.uppercase())
            .replace("__CONFIG_ACCEPT__", configRepository.configFileAccept)
        return newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", html)
    }

    companion object {
        private const val TAG = "LanConfigServer"
        const val DEFAULT_PORT = 8080

        private val MOBILE_WEB_HTML = """
            <!DOCTYPE html>
            <html lang="zh-CN">
            <head>
              <meta charset="UTF-8" />
              <meta name="viewport" content="width=device-width, initial-scale=1.0" />
              <title>TVProxy 局域网配置台</title>
              <style>
                :root { --bg:#0b1120; --card:#131c31; --accent:#38bdf8; --ok:#34d399; --text:#f1f5f9; --muted:#94a3b8; --border:#23324d; }
                * { box-sizing:border-box; }
                body { margin:0; font-family:-apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,sans-serif; background:var(--bg); color:var(--text); padding:16px; }
                .wrap { max-width:680px; margin:0 auto; }
                h1 { font-size:22px; margin:0 0 6px; color:var(--accent); }
                .sub { color:var(--muted); font-size:13px; margin-bottom:16px; }
                .card { background:var(--card); border:1px solid var(--border); border-radius:14px; padding:16px; margin-bottom:16px; }
                .tabs { display:flex; gap:8px; margin-bottom:14px; }
                .tab { flex:1; padding:10px; border-radius:10px; border:1px solid var(--border); background:#0f172a; color:var(--muted); font-weight:600; cursor:pointer; }
                .tab.active { background:rgba(56,189,248,.16); color:var(--accent); border-color:var(--accent); }
                textarea { width:100%; min-height:260px; background:#090e1a; color:#e2e8f0; border:1px solid var(--border); border-radius:10px; padding:12px; font-family:ui-monospace,monospace; font-size:12px; }
                .btn { width:100%; margin-top:12px; padding:12px; border:none; border-radius:10px; background:var(--accent); color:#082f49; font-weight:700; font-size:15px; cursor:pointer; }
                .btn:active { opacity:.85; }
                .row { display:flex; gap:8px; margin-bottom:10px; flex-wrap:wrap; }
                .chip { flex:1; min-width:96px; text-align:center; padding:10px 8px; border-radius:10px; border:1px solid var(--border); background:#0f172a; color:var(--muted); cursor:pointer; font-size:13px; }
                .chip.selected { border-color:var(--ok); color:var(--ok); background:rgba(52,211,153,.14); font-weight:700; }
                .search { width:100%; padding:10px 12px; border-radius:10px; border:1px solid var(--border); background:#090e1a; color:var(--text); margin-bottom:10px; }
                .app-list { max-height:340px; overflow-y:auto; border:1px solid var(--border); border-radius:10px; }
                .app-item { display:flex; align-items:center; justify-content:space-between; padding:10px 12px; border-bottom:1px solid rgba(35,50,77,.6); }
                .app-item:last-child { border-bottom:none; }
                .app-name { font-size:14px; font-weight:600; }
                .app-pkg { font-size:11px; color:var(--muted); }
                .toast { position:fixed; left:50%; bottom:24px; transform:translateX(-50%); background:#1e293b; border:1px solid var(--accent); padding:10px 16px; border-radius:999px; font-size:13px; display:none; }
              </style>
            </head>
            <body>
              <div class="wrap">
                <h1>TVProxy 手机配置端</h1>
                <div class="sub" id="statusBar">正在连接电视端...</div>
                <div class="tabs">
                  <button class="tab active" onclick="switchTab('config', this)">__CORE_NAME__ 配置</button>
                  <button class="tab" onclick="switchTab('split', this)">应用分流名单</button>
                </div>

                <div class="card" id="panel-config">
                  <div class="sub">粘贴或上传 __CORE_NAME__ (__CONFIG_FORMAT_UPPER__) 配置（系统将自动保留 127.0.0.1:9090 Clash API）</div>
                  <input type="file" accept="__CONFIG_ACCEPT__" onchange="loadFile(event)" style="margin-bottom:10px;color:#94a3b8" />
                  <textarea id="configEditor" placeholder="加载中..."></textarea>
                  <button class="btn" onclick="saveConfig()">保存配置并同步至 TV</button>
                </div>

                <div class="card" id="panel-split" style="display:none">
                  <div class="sub">选择 Android VpnService 应用级分流策略：</div>
                  <div class="row">
                    <div class="chip" data-mode="GLOBAL" onclick="setMode('GLOBAL')">全局代理</div>
                    <div class="chip" data-mode="WHITELIST" onclick="setMode('WHITELIST')">白名单（仅所选代理）</div>
                    <div class="chip" data-mode="BLACKLIST" onclick="setMode('BLACKLIST')">黑名单（绕过所选）</div>
                  </div>
                  <input class="search" id="appSearch" placeholder="搜索电视非系统应用名或包名..." oninput="renderApps()" />
                  <div class="app-list" id="appList">正在读取 TV 已安装非系统应用...</div>
                  <button class="btn" onclick="saveSplitTunnel()">保存分流名单并下发至 TV</button>
                </div>
              </div>
              <div class="toast" id="toast"></div>

              <script>
                let currentMode = 'GLOBAL';
                let selectedPkgs = new Set();
                let allApps = [];

                function showToast(msg) {
                  const el = document.getElementById('toast');
                  el.textContent = msg;
                  el.style.display = 'block';
                  clearTimeout(window._t);
                  window._t = setTimeout(() => el.style.display = 'none', 2800);
                }

                function switchTab(name, btn) {
                  document.querySelectorAll('.tab').forEach(t => t.classList.remove('active'));
                  btn.classList.add('active');
                  document.getElementById('panel-config').style.display = name === 'config' ? 'block' : 'none';
                  document.getElementById('panel-split').style.display = name === 'split' ? 'block' : 'none';
                }

                function loadFile(e) {
                  const file = e.target.files[0];
                  if (!file) return;
                  const reader = new FileReader();
                  reader.onload = () => { document.getElementById('configEditor').value = reader.result; };
                  reader.readAsText(file);
                }

                function setMode(mode) {
                  currentMode = mode;
                  document.querySelectorAll('.chip').forEach(c => {
                    c.classList.toggle('selected', c.dataset.mode === mode);
                  });
                }

                function renderApps() {
                  const kw = document.getElementById('appSearch').value.trim().toLowerCase();
                  const list = document.getElementById('appList');
                  const filtered = allApps.filter(a =>
                    a.label.toLowerCase().includes(kw) || a.packageName.toLowerCase().includes(kw)
                  );
                  if (!filtered.length) {
                    list.innerHTML = '<div style="padding:14px;color:#94a3b8;text-align:center">暂无匹配的非系统应用</div>';
                    return;
                  }
                  list.innerHTML = filtered.map(a => {
                    const checked = selectedPkgs.has(a.packageName) ? 'checked' : '';
                    return '<label class="app-item">' +
                      '<div><div class="app-name">' + escapeHtml(a.label) + '</div>' +
                      '<div class="app-pkg">' + escapeHtml(a.packageName) + '</div></div>' +
                      '<input type="checkbox" ' + checked + ' onchange="togglePkg(\'' + a.packageName + '\', this.checked)" />' +
                      '</label>';
                  }).join('');
                }

                function togglePkg(pkg, checked) {
                  if (checked) selectedPkgs.add(pkg); else selectedPkgs.delete(pkg);
                }

                function escapeHtml(s) {
                  return s.replace(/[&<>"']/g, m => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[m]));
                }

                const CONFIG_FORMAT = '__CONFIG_FORMAT__';

                async function saveConfig() {
                  const raw = document.getElementById('configEditor').value;
                  if (CONFIG_FORMAT === 'json') {
                    try { JSON.parse(raw); } catch (e) { showToast('JSON 格式错误: ' + e.message); return; }
                  } else if (!raw.trim()) {
                    showToast('配置内容不能为空');
                    return;
                  }
                  const res = await fetch('/api/config', {
                    method:'POST',
                    headers:{'Content-Type':'application/json'},
                    body: JSON.stringify({ config: raw })
                  });
                  const data = await res.json();
                  showToast(data.message || data.error || '完成');
                  loadStatus();
                }

                async function saveSplitTunnel() {
                  const res = await fetch('/api/split-tunnel', {
                    method:'POST',
                    headers:{'Content-Type':'application/json'},
                    body: JSON.stringify({ mode: currentMode, packages: Array.from(selectedPkgs) })
                  });
                  const data = await res.json();
                  showToast(data.message || data.error || '已下发');
                  loadStatus();
                }

                async function loadStatus() {
                  const r = await fetch('/api/status');
                  const s = await r.json();
                  document.getElementById('statusBar').textContent =
                    '内核: ' + (s.coreName || '__CORE_NAME__') + ' · VPN: ' + s.vpnState + ' (' + s.vpnMessage + ') · 分流: ' + s.splitMode + ' (' + s.splitPackageCount + '个应用)';
                }

                async function bootstrap() {
                  await loadStatus();
                  const cfg = await (await fetch('/api/config')).json();
                  document.getElementById('configEditor').value = cfg.config || '';
                  const appsResp = await (await fetch('/api/apps')).json();
                  allApps = appsResp.apps || [];
                  selectedPkgs = new Set(appsResp.selectedPackages || []);
                  setMode(appsResp.mode || 'GLOBAL');
                  renderApps();
                }

                bootstrap().catch(err => showToast('加载失败: ' + err));
              </script>
            </body>
            </html>
        """.trimIndent()
    }
}
