// PintoTV für Windows: lädt die PintoTV-Oberfläche und holt Sender direkt von zuhause (wie der Fernseher)
const { app, BrowserWindow, session, shell, Menu } = require('electron');
const path = require('path');

const APP_URL = 'https://pintotv-setup.vercel.app/app/';
const UA = 'TiviMate/5.1.6 (Android 11)';
const OWN = /(^|\.)(vercel\.app|supabase\.co|jsdelivr\.net|github\.com|githubusercontent\.com)$/i;

app.commandLine.appendSwitch('enable-features', 'PlatformHEVCDecoderSupport');
if (!app.requestSingleInstanceLock()) app.quit();

function createWindow() {
  const win = new BrowserWindow({
    width: 1440, height: 900, minWidth: 900, minHeight: 600,
    backgroundColor: '#0E1014', autoHideMenuBar: true, title: 'PintoTV',
    icon: path.join(__dirname, 'icon.png'),
    webPreferences: {
      preload: path.join(__dirname, 'preload.js'),
      webSecurity: false,              // Anbieter direkt abrufen (ohne Weiterleitung)
      allowRunningInsecureContent: true // viele Anbieter senden nur über http
    },
  });
  Menu.setApplicationMenu(null);
  win.webContents.setWindowOpenHandler(({ url }) => { shell.openExternal(url); return { action: 'deny' }; });
  win.webContents.on('before-input-event', (e, input) => {
    if (input.type !== 'keyDown') return;
    if (input.key === 'F11') { win.setFullScreen(!win.isFullScreen()); e.preventDefault(); }
    if (input.key === 'F5') { win.reload(); e.preventDefault(); }
    if (input.key === 'Escape' && win.isFullScreen()) win.setFullScreen(false);
  });
  win.webContents.on('did-fail-load', (_e, code, desc, url, isMain) => {
    if (!isMain) return;
    win.loadURL('data:text/html;charset=utf-8,' + encodeURIComponent(
      '<body style="background:#0E1014;color:#fff;font-family:Segoe UI,sans-serif;display:flex;align-items:center;justify-content:center;height:100vh;margin:0">' +
      '<div style="text-align:center"><h2>PintoTV</h2><p>Keine Internetverbindung.</p><button onclick="location.href=\'' + APP_URL + '\'" style="padding:12px 20px;font-size:16px;border:0;border-radius:10px;background:#4C8DFF;color:#fff">Erneut versuchen</button></div></body>'));
  });
  win.loadURL(APP_URL);
}

app.whenReady().then(() => {
  session.defaultSession.webRequest.onBeforeSendHeaders((d, cb) => {
    const h = d.requestHeaders;
    let host = '';
    try { host = new URL(d.url).hostname; } catch {}
    if (!OWN.test(host)) {
      h['User-Agent'] = h['x-pinto-ua'] || UA;
      delete h['Origin']; delete h['Referer'];
    }
    delete h['x-pinto-ua'];
    cb({ requestHeaders: h });
  });
  createWindow();
});
app.on('second-instance', () => { const w = BrowserWindow.getAllWindows()[0]; if (w) { if (w.isMinimized()) w.restore(); w.focus(); } });
app.on('window-all-closed', () => app.quit());
