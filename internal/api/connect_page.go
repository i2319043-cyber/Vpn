package api

import (
	"fmt"
	"html"
	"net/http"
	"strings"
)

// handleConnectPage renders the one-tap activation page the Telegram bot links to.
//
// Flow for the customer:
//
//	bot «🔑 Моя подписка» → https://vpn.example.com/connect/sub_xxx
//	→ кнопка «Открыть AstraVPN» (astravpn://connect?server=…&token=…)
//	→ приложение само подставляет сервер и ключ и включает VPN.
//
// Android may refuse to open a custom scheme from an in-app browser on some builds, so the
// page also shows the raw key and a branded APK download button as a fallback.
func (s *Server) handleConnectPage(w http.ResponseWriter, r *http.Request) {
	token := strings.TrimSpace(r.PathValue("token"))
	if token == "" || !strings.HasPrefix(token, "sub_") {
		http.Error(w, "неверный ключ подписки", http.StatusBadRequest)
		return
	}

	host, https := requestHostAndScheme(r)
	if host == "" {
		http.Error(w, "не удалось определить адрес сервера", http.StatusInternalServerError)
		return
	}
	scheme := "http"
	if https {
		scheme = "https"
	}
	baseURL := scheme + "://" + host
	appLink := fmt.Sprintf("astravpn://connect?server=%s&token=%s", baseURL, token)
	apkURL := store2DefaultAPK(baseURL)

	w.Header().Set("Content-Type", "text/html; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	page := strings.ReplaceAll(connectPageHTML, "{{APP_LINK}}", html.EscapeString(appLink))
	page = strings.ReplaceAll(page, "{{TOKEN}}", html.EscapeString(token))
	page = strings.ReplaceAll(page, "{{APK_URL}}", html.EscapeString(apkURL))
	page = strings.ReplaceAll(page, "{{HOST}}", html.EscapeString(host))
	_, _ = w.Write([]byte(page))
}

// keeps a single source of truth for the client APK path inside this package
func store2DefaultAPK(baseURL string) string {
	return strings.TrimRight(baseURL, "/") + "/download/AstraVPN.apk"
}

const connectPageHTML = `<!doctype html>
<html lang="ru">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>AstraVPN — подключение</title>
<style>
  :root { color-scheme: dark; }
  * { box-sizing: border-box; }
  body {
    margin: 0; min-height: 100vh; display: flex; align-items: center; justify-content: center;
    font-family: -apple-system, "Segoe UI", Roboto, Arial, sans-serif;
    background: radial-gradient(120% 90% at 50% 0%, #0b1b33 0%, #050811 60%); color: #e7eefb;
    padding: 24px;
  }
  .card {
    width: 100%; max-width: 420px; border-radius: 26px; padding: 28px 22px;
    background: linear-gradient(180deg, rgba(19,32,58,.96), rgba(8,14,28,.98));
    border: 1px solid rgba(56,189,248,.28);
    box-shadow: 0 24px 70px rgba(2,10,24,.7);
    text-align: center;
  }
  .logo {
    width: 64px; height: 64px; margin: 0 auto 14px; border-radius: 20px;
    display: flex; align-items: center; justify-content: center; font-size: 30px;
    background: linear-gradient(135deg,#10b981,#22d3ee);
  }
  h1 { font-size: 21px; margin: 0 0 6px; }
  p { color: #93a4c0; font-size: 13.5px; line-height: 1.5; margin: 0 0 18px; }
  .btn {
    display: block; width: 100%; padding: 16px; border-radius: 16px; text-decoration: none;
    font-weight: 800; font-size: 15.5px; color: #041019; background: linear-gradient(135deg,#34d399,#22d3ee);
    box-shadow: 0 10px 26px rgba(34,211,238,.28); margin-bottom: 10px;
  }
  .btn.secondary {
    color: #cfe6ff; background: transparent; border: 1px solid rgba(56,189,248,.45);
    box-shadow: none; font-weight: 700; font-size: 14px;
  }
  .key {
    margin: 16px 0 6px; padding: 12px; border-radius: 12px; background: #070d1a;
    border: 1px dashed rgba(56,189,248,.35); font-family: ui-monospace, Menlo, Consolas, monospace;
    font-size: 12.5px; color: #7dd3fc; word-break: break-all; user-select: all;
  }
  .hint { font-size: 11.5px; color: #64748b; margin-top: 14px; }
  ol { text-align: left; color: #93a4c0; font-size: 12.5px; line-height: 1.65; padding-left: 20px; margin: 0 0 4px; }
</style>
</head>
<body>
  <div class="card">
    <div class="logo">⚡</div>
    <h1>Подключение AstraVPN</h1>
    <p>Нажмите кнопку ниже — приложение само подставит сервер и ваш ключ.</p>

    <a class="btn" href="{{APP_LINK}}">Открыть AstraVPN</a>
    <a class="btn secondary" href="{{APK_URL}}">Скачать приложение (.APK)</a>

    <div class="key">{{TOKEN}}</div>

    <div class="hint">
      Если приложение не открылось автоматически:<br>
      <ol>
        <li>Установите APK по кнопке выше.</li>
        <li>В приложении: «Профиль» → вставьте ключ выше или нажмите «📋 Вставить».</li>
      </ol>
    </div>
  </div>
  <script>
    // Best-effort auto-open; if the app is absent the fallback buttons remain usable.
    setTimeout(function () {
      var link = "{{APP_LINK}}";
      if (link) { try { window.location.href = link; } catch (e) {} }
    }, 400);
  </script>
</body>
</html>
`
