// ControlPhone · NFC 解锁电脑 —— PC 端单文件托盘程序（.NET Framework / WinForms）
// 编译：csc /target:winexe /win32icon:app.ico /r:System.Web.Extensions.dll /codepage:65001 Program.cs
// HTTP 协议与 pc-unlock\PcUnlockAgent.ps1 完全一致，手机端无需改动。

using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.Net;
using System.Net.Sockets;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.ServiceProcess;
using System.Text;
using System.Threading;
using System.Web.Script.Serialization;
using System.Windows.Forms;
using Microsoft.Win32;

[assembly: System.Reflection.AssemblyFileVersion("1.5.7.0")]
[assembly: System.Reflection.AssemblyInformationalVersion("1.5.7")]

namespace ControlPhonePcUnlock
{
    public class Config
    {
        public int port = 8769;
        public string secret = "";
        public string[] allowedUids = new string[0];
        public int windowSec = 60;
        public string bindAddress = "0.0.0.0";
    }

    static class App
    {
        public static string Dir;
        public static string ConfigPath;
        public static string LogPath;
        public static string LogDir;
        public static Config Cfg;
        public static UnlockServer Server;
        public static DateTime? ServerStart;
        public static Action<string> LogHook;
        public static Action NotifyStateHook;
        static readonly object LogLock = new object();

        public static void Init()
        {
            Dir = Path.GetDirectoryName(Application.ExecutablePath);
            ConfigPath = Path.Combine(Dir, "config.json");
            // 日志统一放 Windows 临时目录，不跟程序文件混在一起
            string logDir = Path.Combine(Path.GetTempPath(), "ControlPhoneUnlock");
            try { Directory.CreateDirectory(logDir); }
            catch { logDir = Dir; }
            LogDir = logDir;
            LogPath = Path.Combine(logDir, "pc.log");
        }

        public static bool ConfigExisted()
        {
            return File.Exists(ConfigPath);
        }

        public static Config LoadConfig()
        {
            try
            {
                if (File.Exists(ConfigPath))
                {
                    string txt = File.ReadAllText(ConfigPath, Encoding.UTF8);
                    var ser = new JavaScriptSerializer();
                    var c = ser.Deserialize<Config>(txt);
                    if (c != null)
                    {
                        if (string.IsNullOrEmpty(c.secret)) c.secret = NewSecret();
                        if (c.allowedUids == null) c.allowedUids = new string[0];
                        if (c.windowSec <= 0) c.windowSec = 60;
                        if (string.IsNullOrEmpty(c.bindAddress)) c.bindAddress = "0.0.0.0";
                        return c;
                    }
                }
            }
            catch (Exception ex)
            {
                Log("读取 config.json 失败，按默认配置启动：" + ex.Message);
            }
            var d = new Config();
            d.secret = NewSecret();
            return d;
        }

        public static void SaveConfig()
        {
            var ser = new JavaScriptSerializer();
            // 带 BOM：Windows PowerShell 5.1 的 Get-Content 默认按 ANSI 读，否则中文会乱码
            File.WriteAllText(ConfigPath, ser.Serialize(Cfg), new UTF8Encoding(true));
        }

        public static string NewSecret()
        {
            var b = new byte[16];
            using (var rng = new RNGCryptoServiceProvider()) rng.GetBytes(b);
            var sb = new StringBuilder();
            foreach (byte x in b) sb.Append(x.ToString("x2"));
            return sb.ToString();
        }

        public static void Log(string text)
        {
            string line = string.Format("[{0}] {1}", DateTime.Now.ToString("yyyy-MM-dd HH:mm:ss"), text);
            try
            {
                lock (LogLock) { File.AppendAllText(LogPath, line + Environment.NewLine, Encoding.UTF8); }
            }
            catch { }
            var h = LogHook;
            if (h != null) { try { h(line); } catch { } }
        }

        public static string[] LocalIPv4()
        {
            var list = new List<string>();
            try
            {
                foreach (var ni in System.Net.NetworkInformation.NetworkInterface.GetAllNetworkInterfaces())
                {
                    if (ni.OperationalStatus != System.Net.NetworkInformation.OperationalStatus.Up) continue;
                    if (ni.NetworkInterfaceType == System.Net.NetworkInformation.NetworkInterfaceType.Loopback) continue;
                    string nm = ni.Name.ToLowerInvariant();
                    // 过滤掉虚拟网卡（Hyper-V / WSL / VMware / VirtualBox / docker），这些地址手机连不到
                    if (nm.Contains("vethernet") || nm.Contains("vmware") || nm.Contains("virtualbox")
                        || nm.Contains("wsl") || nm.Contains("docker") || nm.Contains("loopback")) continue;
                    foreach (var ua in ni.GetIPProperties().UnicastAddresses)
                    {
                        if (ua.Address.AddressFamily != AddressFamily.InterNetwork) continue;
                        string s = ua.Address.ToString();
                        if (s.StartsWith("169.254.")) continue;
                        if (s.StartsWith("172.1") || s.StartsWith("172.2") || s.StartsWith("172.3")) continue;
                        if (!list.Contains(s)) list.Add(s);
                    }
                }
            }
            catch { }
            if (list.Count == 0) list.Add("127.0.0.1");
            return list.ToArray();
        }

        public static bool AutoStartEnabled()
        {
            try
            {
                using (var k = Registry.CurrentUser.OpenSubKey(@"Software\Microsoft\Windows\CurrentVersion\Run", false))
                {
                    if (k == null) return false;
                    return k.GetValue("ControlPhonePcUnlock") != null;
                }
            }
            catch { return false; }
        }

        public static void SetAutoStart(bool on)
        {
            using (var k = Registry.CurrentUser.OpenSubKey(@"Software\Microsoft\Windows\CurrentVersion\Run", true))
            {
                if (k == null) throw new Exception("无法写入注册表 Run 项");
                if (on) k.SetValue("ControlPhonePcUnlock", "\"" + Application.ExecutablePath + "\" --tray");
                else k.DeleteValue("ControlPhonePcUnlock", false);
            }
        }
    }

    static class Win
    {
        [DllImport("kernel32.dll", SetLastError = true)]
        public static extern uint SetThreadExecutionState(uint esFlags);

        [DllImport("user32.dll")]
        public static extern void mouse_event(uint dwFlags, int dx, int dy, uint dwData, UIntPtr extra);

        [DllImport("user32.dll", SetLastError = true)]
        public static extern IntPtr OpenInputDesktop(uint dwFlags, bool fInherit, uint dwDesiredAccess);

        [DllImport("user32.dll", SetLastError = true)]
        public static extern bool CloseDesktop(IntPtr h);

        [DllImport("user32.dll", SetLastError = true)]
        public static extern bool GetUserObjectInformation(IntPtr hObj, int nIndex, StringBuilder info, uint nLen, out uint need);

        [DllImport("user32.dll", SetLastError = true)]
        public static extern bool SetThreadDesktop(IntPtr h);

        [DllImport("user32.dll", SetLastError = true)]
        public static extern void keybd_event(byte bVk, byte bScan, uint dwFlags, UIntPtr extra);

        [DllImport("user32.dll", SetLastError = true)]
        public static extern bool LockWorkStation();

        public const uint ES_CONTINUOUS = 0x80000000;
        public const uint ES_SYSTEM_REQUIRED = 0x1;
        public const uint ES_DISPLAY_REQUIRED = 0x2;
        public const uint MOUSEEVENTF_MOVE = 0x1;

        public static string InputDesktopName()
        {
            IntPtr h = OpenInputDesktop(0, false, 0x0001);
            if (h == IntPtr.Zero) return "";
            try
            {
                var sb = new StringBuilder(256);
                uint need = 0;
                if (!GetUserObjectInformation(h, 2, sb, (uint)(sb.Capacity * sizeof(char)), out need)) return "";
                return sb.ToString();
            }
            finally { CloseDesktop(h); }
        }

        // WTS 会话标志：0=锁着，1=没锁。这是唯一可靠的判锁方式 ——
        // OpenInputDesktop 在真正锁屏时仍会返回 Default（实测 20:28 全程 flags=0，桌面名却判成 unlocked），
        // 托盘以前信的就是这个假信号，于是"手机碰卡时以为电脑没锁、根本不投请求"。
        // 2026-12-25 21:19 再次修正：实测 WTSSessionInfoEx 在 Level 之后有 4 字节对齐填充，结构是
        //   @0 Level=1 / @4 填充=0 / @8 SessionId / @12 SessionState / @16 SessionFlags / @20 WinStationName
        // 旧代码读的 @12 是 SessionState（活跃会话恒为 0=WTSActive），于是解锁成功后仍报 locked、
        // 一路掉进令牌兜底，手机侧 /status 也永远看到 locked（"电脑实际解开了却报失败"的真凶）。
        [DllImport("wtsapi32.dll", SetLastError = true, CharSet = CharSet.Unicode)]
        static extern bool WTSQuerySessionInformationW(IntPtr server, uint session, int wtsClass, out IntPtr buf, out uint bytes);
        [DllImport("wtsapi32.dll")] static extern void WTSFreeMemory(IntPtr p);
        [DllImport("kernel32.dll")] static extern uint WTSGetActiveConsoleSessionId();

        public static int WtsLockFlags()
        {
            IntPtr b = IntPtr.Zero; uint n = 0;
            try
            {
                if (!WTSQuerySessionInformationW(IntPtr.Zero, 0xFFFFFFFF, 25, out b, out n) || b == IntPtr.Zero) return -2;
                if (n < 24) return -3;
                if (Marshal.ReadInt32(b, 0) != 1) return -4;
                int cur = (int)WTSGetActiveConsoleSessionId();
                int off = (Marshal.ReadInt32(b, 8) == cur) ? 16 : ((Marshal.ReadInt32(b, 4) == cur) ? 12 : -1);
                if (off < 0) return -5;
                int f = Marshal.ReadInt32(b, off);
                return (f == 0 || f == 1) ? f : -6;
            }
            catch { return -9; }
            finally { if (b != IntPtr.Zero) WTSFreeMemory(b); }
        }

        public static string SessionState()
        {
            int f = WtsLockFlags();
            if (f == 0) return "locked";
            if (f == 1) return "unlocked";
            string n = InputDesktopName();          // WTS 读数异常时才退回桌面名
            if (string.IsNullOrEmpty(n)) return "locked";
            return n == "Default" ? "unlocked" : "locked";
        }

        // 把锁屏"屏保层"点掉：切到当前输入桌面（锁屏时是 Winlogon）敲一下空格+挪一下鼠标，
        // 让登录界面从"只显示时钟"进到"显示用户磁贴"，凭据提供程序才能被枚举并自动登录。
        public static bool DismissLockScreen()
        {
            IntPtr desk = OpenInputDesktop(0, false, 0x0001 | 0x0080 | 0x0100); // READOBJECTS|WRITEOBJECTS|SWITCHDESKTOP
            if (desk == IntPtr.Zero) return false;
            bool ok = false;
            var t = new Thread(delegate()
            {
                try
                {
                    if (SetThreadDesktop(desk))
                    {
                        keybd_event((byte)0x20, (byte)0, 0, UIntPtr.Zero); // SPACE down
                        Thread.Sleep(80);
                        keybd_event((byte)0x20, (byte)0, 2, UIntPtr.Zero); // SPACE up
                        Thread.Sleep(80);
                        mouse_event(MOUSEEVENTF_MOVE, 2, 0, 0, UIntPtr.Zero);
                        mouse_event(MOUSEEVENTF_MOVE, -2, 0, 0, UIntPtr.Zero);
                        ok = true;
                    }
                }
                catch { }
            });
            t.IsBackground = true;
            t.Start();
            t.Join(1200);
            CloseDesktop(desk);
            return ok;
        }

        public static bool WakeDisplay()
        {
            uint flags = ES_CONTINUOUS | ES_DISPLAY_REQUIRED | ES_SYSTEM_REQUIRED;
            for (int i = 0; i < 3; i++)
            {
                SetThreadExecutionState(flags);
                if (i == 0) mouse_event(MOUSEEVENTF_MOVE, 1, 0, 0, UIntPtr.Zero);
                else mouse_event(MOUSEEVENTF_MOVE, -1, 0, 0, UIntPtr.Zero);
                Thread.Sleep(180);
            }
            SetThreadExecutionState(ES_CONTINUOUS);
            return true;
        }
    }

    class UnlockServer
    {
        TcpListener listener;
        Thread thread;
        volatile bool running;

        public bool IsRunning { get { return running; } }

        public static void Respond(NetworkStream ns, int code, string body)
        {
            Respond(ns, code, body, "application/json; charset=utf-8");
        }

        public static void Respond(NetworkStream ns, int code, string body, string contentType)
        {
            string reason = "OK";
            if (code == 400) reason = "Bad Request";
            else if (code == 401) reason = "Unauthorized";
            else if (code == 403) reason = "Forbidden";
            else if (code == 404) reason = "Not Found";
            else if (code == 500) reason = "Internal Server Error";
            byte[] data = Encoding.UTF8.GetBytes(body);
            string head = string.Format(
                "HTTP/1.1 {0} {1}\r\nContent-Type: {3}\r\n" +
                "Content-Length: {2}\r\nConnection: close\r\nCache-Control: no-store\r\n\r\n",
                code, reason, data.Length, contentType);
            byte[] hb = Encoding.ASCII.GetBytes(head);
            ns.Write(hb, 0, hb.Length);
            ns.Write(data, 0, data.Length);
            ns.Flush();
        }

        public static string DiagText()
        {
            var sb = new StringBuilder();
            sb.AppendLine("ControlPhone 解锁服务 · 自检报告 " + DateTime.Now.ToString("yyyy-MM-dd HH:mm:ss"));
            sb.AppendLine();

            try
            {
                string exe = Application.ExecutablePath;
                sb.AppendLine("exe 路径 = " + exe);
                FileVersionInfo vi = FileVersionInfo.GetVersionInfo(exe);
                sb.AppendLine("exe 版本 = " + vi.FileVersion + "（产品 " + vi.ProductVersion + "）");
                sb.AppendLine("exe 字节 = " + new FileInfo(exe).Length + "，修改 " + File.GetLastWriteTime(exe).ToString("yyyy-MM-dd HH:mm:ss"));
                sb.AppendLine("监听 = " + App.Cfg.bindAddress + ":" + App.Cfg.port + "，白名单 " + App.Cfg.allowedUids.Length + " 个");
                sb.AppendLine("当前会话 = " + Win.SessionState());
            }
            catch (Exception ex) { sb.AppendLine("exe 信息读取失败：" + ex.Message); }

            sb.AppendLine();
            sb.AppendLine("[凭据提供程序]");
            try
            {
                string dll = TokenIo.DllPath;
                sb.AppendLine("DLL 路径 = " + dll);
                if (File.Exists(dll))
                {
                    var fi = new FileInfo(dll);
                    sb.AppendLine("DLL 字节 = " + fi.Length + "，修改 " + fi.LastWriteTime.ToString("yyyy-MM-dd HH:mm:ss"));
                    sb.AppendLine("DLL SHA256 = " + Hash(dll));
                }
                else sb.AppendLine("DLL 不存在（没启用过或解出失败）");
                sb.AppendLine("已注册 = " + Provider.Registered() + "，DLL 就位 = " + Provider.DllPresent());
                sb.AppendLine("筛选器已注册 = " + Provider.FilterRegistered());
                sb.AppendLine("点一下服务 = " + Provider.NudgeServiceState() + "，工具 = " + (File.Exists(Provider.NudgePath) ? Provider.NudgePath : "缺失"));
                // 服务指向的 exe 是不是"当前这个" —— 换文件后没点『修好/启用』，服务还在跑旧文件，症状就是"Running 但没反应"
                try
                {
                    using (var k = Registry.LocalMachine.OpenSubKey(Provider.SvcKey))
                    {
                        string img = k == null ? "（读不到键）" : (k.GetValue("ImagePath") as string);
                        sb.AppendLine("服务 ImagePath = " + img);
                        sb.AppendLine("当前 exe     = " + Application.ExecutablePath);
                        bool same = img != null && img.IndexOf(Application.ExecutablePath, StringComparison.OrdinalIgnoreCase) >= 0;
                        sb.AppendLine("两者一致 = " + same);
                    }
                }
                catch (Exception ex) { sb.AppendLine("服务 ImagePath = 读取失败（" + ex.Message + "）"); }
                string nok = Path.Combine(TokenIo.Dir, "nudge.ok");
                if (File.Exists(nok))
                {
                    string last = "";
                    try { last = File.ReadAllText(nok).Trim(); } catch { }
                    sb.AppendLine("nudge.ok 最后结果 = " + last + "（文件时间 " + new FileInfo(nok).LastWriteTime.ToString("yyyy-MM-dd HH:mm:ss") + "）");
                }
                else sb.AppendLine("nudge.ok = 还没出现过（服务从没注入成功过）");
                string svc = Provider.SvcLogPath;
                if (File.Exists(svc))
                {
                    sb.AppendLine("---- svc.log 末尾 ----");
                    try
                    {
                        string[] all = File.ReadAllLines(svc);
                        int from = Math.Max(0, all.Length - 25);
                        for (int i = from; i < all.Length; i++) sb.AppendLine(all[i]);
                    }
                    catch { sb.AppendLine("（svc.log 读取失败）"); }
                }
                else sb.AppendLine("svc.log = 不存在（服务从没启动过）");
                sb.AppendLine("installed.flag = " + File.Exists(Provider.InstalledFlag) + "，safe.flag = " + File.Exists(Provider.SafeFlag));
                string mode = Path.Combine(TokenIo.Dir, "pkgmode.bin");
                string modeTxt = "无（默认方案 0）";
                try { if (File.Exists(mode)) modeTxt = File.ReadAllText(mode).Trim(); } catch { }
                sb.AppendLine("pkgmode.bin = " + modeTxt);
                string cred = Path.Combine(TokenIo.Dir, "cred.bin");
                if (File.Exists(cred))
                {
                    var fi2 = new FileInfo(cred);
                    sb.AppendLine("cred.bin = " + fi2.Length + " 字节，修改 " + fi2.LastWriteTime.ToString("yyyy-MM-dd HH:mm:ss"));
                }
                else sb.AppendLine("cred.bin 不存在（密码没录）");
                string tk = Path.Combine(TokenIo.Dir, "token.bin");
                sb.AppendLine("token.bin = " + (File.Exists(tk) ? "存在" : "无"));
                if (TokenIo.AutoReqExists())
                {
                    string body = "";
                    try { body = File.ReadAllText(TokenIo.ReqPath).Replace("\r", "").Replace("\n", " "); } catch { }
                    sb.AppendLine("auto.req = 存在（" + body + "）");
                }
                else sb.AppendLine("auto.req = 无");
            }
            catch (Exception ex) { sb.AppendLine("组件信息读取失败：" + ex.Message); }

            sb.AppendLine();
            sb.AppendLine("[cp.log 最后 40 行]");
            try
            {
                string p = Path.Combine(TokenIo.Dir, "cp.log");
                if (!File.Exists(p)) sb.AppendLine("(cp.log 不存在：DLL 从没被加载过，或权限不足)");
                else
                {
                    string[] all;
                    try { all = File.ReadAllLines(p, Encoding.UTF8); } catch { all = File.ReadAllLines(p); }
                    int start = Math.Max(0, all.Length - 40);
                    for (int i = start; i < all.Length; i++) sb.AppendLine(all[i]);
                    sb.AppendLine("(共 " + all.Length + " 行)");
                }
            }
            catch (Exception ex) { sb.AppendLine("cp.log 读取失败：" + ex.Message); }
            return sb.ToString();
        }

        static string Hash(string path)
        {
            try
            {
                using (var sha = SHA256.Create())
                using (var fs = File.OpenRead(path))
                {
                    byte[] h = sha.ComputeHash(fs);
                    var sb = new StringBuilder();
                    foreach (byte b in h) sb.Append(b.ToString("x2"));
                    return sb.ToString().ToUpperInvariant();
                }
            }
            catch { return "(算不出来)"; }
        }

        public string Start()
        {
            int port = App.Cfg.port;
            try
            {
                IPAddress ip = IPAddress.Parse(App.Cfg.bindAddress);
                listener = new TcpListener(ip, port);
                listener.Server.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true);
                listener.Start();
            }
            catch (Exception ex)
            {
                running = false;
                return "端口 " + port + " 启动失败：" + ex.Message;
            }
            running = true;
            App.ServerStart = DateTime.Now;
            thread = new Thread(Loop);
            thread.IsBackground = true;
            thread.Start();
            App.Log("服务启动，监听 " + App.Cfg.bindAddress + ":" + port + "，白名单 " + App.Cfg.allowedUids.Length + " 个");
            return null;
        }

        public void Stop()
        {
            running = false;
            try { if (listener != null) listener.Stop(); } catch { }
            try { if (thread != null) thread.Join(1500); } catch { }
            App.ServerStart = null;
        }

        void Loop()
        {
            while (running)
            {
                TcpClient c;
                try { c = listener.AcceptTcpClient(); }
                catch { if (!running) break; Thread.Sleep(200); continue; }
                ThreadPool.QueueUserWorkItem(HandleClient, c);
            }
        }

        void HandleClient(object state)
        {
            TcpClient client = (TcpClient)state;
            try
            {
                client.ReceiveTimeout = 5000;
                var ns = client.GetStream();
                string raw = ReadHead(ns);
                if (string.IsNullOrEmpty(raw)) { client.Close(); return; }

                string[] lines = raw.Split(new string[] { "\r\n" }, StringSplitOptions.None);
                string[] first = lines[0].Split(' ');
                if (first.Length < 2)
                {
                    Respond(ns, 400, "{\"ok\":false,\"state\":\"none\",\"message\":\"请求格式错误\"}");
                    client.Close(); return;
                }
                string path = first[1].Split('?')[0].TrimEnd('/');
                if (path.Length == 0) path = "/";

                var headers = new Dictionary<string, string>();
                for (int i = 1; i < lines.Length; i++)
                {
                    string ln = lines[i];
                    if (ln.Length == 0) break;
                    int idx = ln.IndexOf(':');
                    if (idx > 0) headers[ln.Substring(0, idx).Trim().ToLowerInvariant()] = ln.Substring(idx + 1).Trim();
                }

                string remote = "";
                try { remote = client.Client.RemoteEndPoint.ToString(); } catch { }

                if (path == "/status")
                {
                    string body = "{\"ok\":true,\"state\":\"" + Win.SessionState() + "\",\"uptime\":\""
                        + UpTime() + "\",\"uids\":" + App.Cfg.allowedUids.Length + ",\"port\":" + App.Cfg.port
                        + ",\"message\":\"agent 在线\"}";
                    Respond(ns, 200, body);
                    App.Log("status <- " + remote + " state=" + Win.SessionState());
                    client.Close();
                    return;
                }

                if (path == "/diag")
                {
                    // 只允许本机浏览器访问（排障用，不参与 HMAC）
                    bool local = remote.StartsWith("127.0.0.1") || remote.StartsWith("[::1]") || remote.StartsWith("::1");
                    if (!local) { Respond(ns, 403, "{\"ok\":false,\"message\":\"/diag 只允许本机访问\"}"); client.Close(); return; }
                    Respond(ns, 200, DiagText(), "text/plain; charset=utf-8");
                    client.Close();
                    return;
                }

                if (path != "/unlock" && path != "/lock")
                {
                    Respond(ns, 404, "{\"ok\":false,\"state\":\"none\",\"message\":\"未知端点\"}");
                    client.Close();
                    return;
                }

                string uid = headers.ContainsKey("x-cp-uid") ? headers["x-cp-uid"].ToUpperInvariant() : "";
                string tsRaw = headers.ContainsKey("x-cp-ts") ? headers["x-cp-ts"] : "";
                string sig = headers.ContainsKey("x-cp-sig") ? headers["x-cp-sig"].ToLowerInvariant() : "";

                if (string.IsNullOrEmpty(App.Cfg.secret))
                {
                    Respond(ns, 401, "{\"ok\":false,\"state\":\"auth\",\"message\":\"PC 端未配置密钥\"}");
                    client.Close(); return;
                }
                if (uid.Length == 0)
                {
                    Respond(ns, 401, "{\"ok\":false,\"state\":\"auth\",\"message\":\"缺少 X-CP-UID\"}");
                    App.Log("拒绝 " + path + "：缺少 UID（" + remote + "）");
                    client.Close(); return;
                }
                if (App.Cfg.allowedUids.Length > 0)
                {
                    bool hit = false;
                    foreach (string u in App.Cfg.allowedUids)
                    {
                        if (u != null && u.Trim().ToUpperInvariant() == uid) { hit = true; break; }
                    }
                    if (!hit)
                    {
                        Respond(ns, 401, "{\"ok\":false,\"state\":\"auth\",\"message\":\"UID " + uid + " 不在白名单\"}");
                        App.Log("拒绝 " + path + "：UID " + uid + " 不在白名单（" + remote + "）");
                        client.Close(); return;
                    }
                }

                long ts;
                if (!long.TryParse(tsRaw, out ts))
                {
                    Respond(ns, 400, "{\"ok\":false,\"state\":\"auth\",\"message\":\"X-CP-TS 不是整数\"}");
                    client.Close(); return;
                }
                long now = (long)(DateTime.UtcNow - new DateTime(1970, 1, 1)).TotalSeconds;
                if (Math.Abs(now - ts) > App.Cfg.windowSec)
                {
                    Respond(ns, 401, "{\"ok\":false,\"state\":\"auth\",\"message\":\"时间戳偏差过大（手机与电脑时间不同步？）\"}");
                    App.Log("拒绝 " + path + "：ts 偏差 " + (now - ts) + "s（" + remote + "）");
                    client.Close(); return;
                }

                string expect = Hmac(App.Cfg.secret, path + "|" + uid + "|" + ts);
                if (expect != sig)
                {
                    Respond(ns, 401, "{\"ok\":false,\"state\":\"auth\",\"message\":\"签名不匹配（密钥抄错了？）\"}");
                    App.Log("拒绝 " + path + "：签名不匹配 uid=" + uid + "（" + remote + "）");
                    client.Close(); return;
                }

                if (path == "/lock")
                {
                    // 锁定前把待处理的解锁请求作废，免得下次锁屏时残留的请求把密码又交一遍
                    TokenIo.ClearAutoReq();
                    TokenIo.Clear();
                    bool done = Win.LockWorkStation();
                    // 锁屏不是同步生效的：慢机器上 700ms 还没锁上，如实回报"未锁"
                    // 会让手机后面每次碰卡都走"已解锁"分支，什么都试不出来。
                    string st = "unlocked";
                    for (int i = 0; i < 20; i++)
                    {
                        Thread.Sleep(150);
                        st = Win.SessionState();
                        if (st == "locked") break;
                    }
                    Respond(ns, 200, "{\"ok\":true,\"state\":\"" + st + "\",\"message\":\""
                        + (done ? "已发送锁定指令" : "锁定指令调用失败") + "\"}");
                    App.Log("lock  uid=" + uid + " 调用=" + done + " 状态=" + st + "（" + remote + "）");
                    client.Close();
                    return;
                }

                string before = Win.SessionState();
                Win.WakeDisplay();
                Thread.Sleep(250);
                string after = Win.SessionState();
                before = after;      // 唤醒后再看一眼：显示器刚亮/锁屏刚起来时第一眼可能看错

                // ① 首选：写 auto.req，让锁屏里的凭据提供程序自己提交密码（一次到位，不用按键）
                bool autoTried = false;
                bool autoOk = false;
                long autoMs = 0;
                if (before == "locked")
                {
                    autoTried = TokenIo.WriteAutoReq(uid);
                    if (autoTried)
                    {
                        // 锁屏停在"只显示时钟"那层时，LogonUI 根本不枚举凭据提供程序，
                        // 只写请求是不够的（这就是"还得按一下键鼠才出密码框"的原因）。
                        // 所以紧接着让 SYSTEM 的「点一下」服务替用户按一下空格，把锁屏推进到凭据页；
                        // 一旦推进，枚举就在请求有效期内发生 → 磁贴顶成默认 → Windows 自己提交。
                        var bg = new Thread(delegate()
                        {
                            try
                            {
                                // 连点两次：第一次可能落在锁屏还没渲染完的瞬间，
                                // 隔 1.2 秒再点一次，确保"时钟层→凭据页"这一下一定发生。
                                Thread.Sleep(350);
                                if (Win.SessionState() != "unlocked")
                                {
                                    Provider.FireNudge();
                                    Thread.Sleep(1200);
                                    if (Win.SessionState() != "unlocked") Provider.FireNudge();
                                }
                            }
                            catch { }
                        });
                        bg.IsBackground = true;
                        bg.Start();

                        DateTime t0 = DateTime.Now;
                        for (int i = 0; i < 30; i++)        // 最多等 6 秒
                        {
                            Thread.Sleep(200);
                            after = Win.SessionState();
                            if (after == "unlocked") break;
                        }
                        autoMs = (long)(DateTime.Now - t0).TotalMilliseconds;
                        autoOk = (after == "unlocked");
                    }
                }

                if (autoOk)
                {
                    Respond(ns, 200, "{\"ok\":true,\"state\":\"unlocked\",\"mode\":\"cp\",\"ms\":" + autoMs
                        + ",\"message\":\"已通过 NFC 一次解锁（" + (autoMs / 1000.0).ToString("0.0") + " 秒）\"}");
                    App.Log("unlock uid=" + uid + " " + before + "->unlocked（凭据自动提交 " + autoMs + "ms，" + remote + "）");
                    Provider.DumpCpLogToMainLog(24);
                    client.Close();
                    return;
                }

                // ② 兜底：老办法（一次性令牌 + 点一下服务替用户按键），行为与 1.4.0 一致
                TokenIo.ClearAutoReq();
                bool tokenDrop = false;
                bool nudged = false;
                string nudgeDetail = "未触发";
                if (before == "locked")
                {
                    tokenDrop = TokenIo.Write(uid);
                    nudged = Provider.FireNudgeWait(2800, out nudgeDetail);
                    Thread.Sleep(400);
                    after = Win.SessionState();
                }

                if (after == "locked" && tokenDrop)
                {
                    // 令牌已投放，等登录界面把锁屏解开（最多等 20 秒，期间隔几次再点一下屏保层）
                    string st = after;
                    for (int i = 0; i < 40; i++)
                    {
                        Thread.Sleep(500);
                        st = Win.SessionState();
                        if (st == "unlocked") break;
                        if (i == 3 || i == 8) Provider.FireNudge();
                    }
                    if (st == "unlocked")
                    {
                        // 解锁通了，但如果"替你按键"没成，屏幕可能还黑着/停在时钟上，得如实报出来
                        string noteTxt = nudged ? "" : ("；但替你按键没成（" + nudgeDetail + "），屏幕可能还得动一下");
                        Respond(ns, 200, "{\"ok\":true,\"state\":\"unlocked\",\"message\":\"已通过 NFC 解锁锁屏" + noteTxt + "\"}");
                        App.Log("unlock uid=" + uid + " " + before + "->unlocked（令牌解锁，点一下=" + nudged + " " + nudgeDetail + "，" + remote + "）");
                        Provider.DumpCpLogToMainLog(24);
                    }
                    else
                    {
                        // 令牌别删：留着，用户随手按一下键盘/点一下屏幕就会自动进桌面
                        string cp = Provider.LastCpStatus();
                        string hint;
                        if (!nudged)
                            hint = "登录界面没有自动提交密码，『替你按键』也没生效（" + nudgeDetail + "）：请到设置页重新点一次「启用」（会同时更新解锁组件与点一下服务）后再碰标签";
                        else if (cp.Length == 0)
                            hint = "锁屏没有自己把密码交上去（可能是解锁组件还是旧版 1.0.0）：到设置页重新点一次「启用」，让 1.5.0 的自动提交组件装进去；令牌 " + TokenIo.TtlSeconds + " 秒内仍有效";
                        else if (cp == "0xC000000D") hint = "电脑拒绝：参数不合法 0xC000000D（本次已自动换下一套认证方案，再碰一次标签）";
                        else if (cp == "0xC000006A" || cp == "0xC0000064") hint = "密码或用户名不对（" + cp + "），请重新录入电脑登录密码";
                        else hint = "电脑拒绝，代码 " + cp + "（再碰一次标签会自动换下一套认证方案）";
                        Respond(ns, 200, "{\"ok\":false,\"state\":\"locked\",\"message\":\"" + hint.Replace("\"", "'") + "\"}");
                        App.Log("unlock uid=" + uid + " 令牌投放后仍锁定 cp=" + cp + " 点一下=" + nudged + "（" + remote + "）");
                        Provider.DumpCpLogToMainLog(24);
                    }
                }
                else if (after == "unlocked")
                {
                    Respond(ns, 200, "{\"ok\":true,\"state\":\"unlocked\",\"message\":\"显示器已唤醒，会话已解锁\"}");
                    App.Log("unlock uid=" + uid + " " + before + "->unlocked（" + remote + "）");
                }
                else
                {
                    Respond(ns, 200, "{\"ok\":true,\"state\":\"locked\",\"message\":\"显示器已唤醒，但会话仍锁定（未安装锁屏解锁组件，需手动输入密码）\"}");
                    App.Log("unlock uid=" + uid + " " + before + "->locked 显示器已唤醒（" + remote + "）");
                }
                client.Close();
            }
            catch (Exception ex)
            {
                App.Log("请求处理异常: " + ex.Message);
                try { client.Close(); } catch { }
            }
        }

        static string ReadHead(NetworkStream ns)
        {
            ns.ReadTimeout = 4000;
            byte[] buf = new byte[4096];
            var sb = new StringBuilder();
            DateTime deadline = DateTime.Now.AddSeconds(6);
            while (DateTime.Now < deadline)
            {
                int n;
                try { n = ns.Read(buf, 0, buf.Length); }
                catch { break; }
                if (n <= 0) break;
                sb.Append(Encoding.ASCII.GetString(buf, 0, n));
                if (sb.ToString().Contains("\r\n\r\n")) break;
                if (sb.Length > 8192) break;
            }
            return sb.ToString();
        }

        static string UpTime()
        {
            if (App.ServerStart == null) return "00:00:00";
            TimeSpan t = DateTime.Now - App.ServerStart.Value;
            return string.Format("{0:00}:{1:00}:{2:00}", t.Hours, t.Minutes, t.Seconds);
        }

        public static string Hmac(string secret, string data)
        {
            using (var h = new HMACSHA256(Encoding.UTF8.GetBytes(secret)))
            {
                byte[] b = h.ComputeHash(Encoding.UTF8.GetBytes(data));
                var sb = new StringBuilder();
                foreach (byte x in b) sb.Append(x.ToString("x2"));
                return sb.ToString();
            }
        }
    }

    // 一次性解锁令牌：写盘后由登录界面的凭据提供程序（NfcUnlockCredProvider.dll）取走并使用
    static class TokenIo
    {
        public const string Dir = @"C:\ProgramData\ControlPhoneUnlock";
        // 令牌有效期：碰标签后即使停在屏保时钟界面，55 秒内随手按一下就能自动进桌面
        public const int TtlSeconds = 55;
        public static string TokenPath { get { return Path.Combine(Dir, "token.bin"); } }
        public static string ReqPath { get { return Path.Combine(Dir, "auto.req"); } }
        public static string CredPath { get { return Path.Combine(Dir, "cred.bin"); } }
        public static string DllPath { get { return Path.Combine(Dir, "NfcUnlockCredProvider.dll"); } }

        // 凭据提供程序是否已装好（cred.bin 与 dll 都在）
        public static bool ProviderInstalled()
        {
            try { return File.Exists(CredPath) && File.Exists(DllPath); }
            catch { return false; }
        }

        public static bool Write(string uid)
        {
            if (!ProviderInstalled()) return false;
            string secret = App.Cfg.secret;
            if (string.IsNullOrEmpty(secret)) return false;

            long exp = (long)(DateTime.UtcNow - new DateTime(1970, 1, 1, 0, 0, 0, DateTimeKind.Utc)).TotalSeconds + TtlSeconds;
            string nonce = Guid.NewGuid().ToString("N").Substring(0, 8);
            string msg = "exp=" + exp + ";uid=" + uid.ToUpperInvariant() + ";nonce=" + nonce;
            string mac = UnlockServer.Hmac(secret, msg);
            try
            {
                if (!Directory.Exists(Dir)) Directory.CreateDirectory(Dir);
                File.WriteAllText(TokenPath, msg + ";mac=" + mac, new UTF8Encoding(false));
                return true;
            }
            catch (Exception ex)
            {
                App.Log("写解锁令牌失败: " + ex.Message);
                return false;
            }
        }

        public static void Clear()
        {
            try { if (File.Exists(TokenPath)) File.Delete(TokenPath); }
            catch { }
        }

        // ---- 自动解锁请求（1.5.0 新增）：不需要任何人按键，让登录界面自己把密码交上去 ----
        // 内容：id / ts / uid。凭据提供程序每 200ms 看一眼，发现新请求就 CredentialsChanged，
        // 重新选中自己那块磁贴并返回 autoLogon=TRUE，Windows 随即自动提交。
        static long _reqSeq = 0;

        public static bool WriteAutoReq(string uid)
        {
            if (!ProviderInstalled()) return false;
            try
            {
                if (!Directory.Exists(Dir)) Directory.CreateDirectory(Dir);
                long id = (long)(DateTime.UtcNow - new DateTime(1970, 1, 1)).TotalMilliseconds;
                long seq = Interlocked.Increment(ref _reqSeq);
                id = id * 10 + (seq % 10);
                long ts = (long)(DateTime.UtcNow - new DateTime(1970, 1, 1)).TotalSeconds;
                File.WriteAllText(ReqPath,
                    "id=" + id + "\nts=" + ts + "\nuid=" + uid.ToUpperInvariant() + "\n",
                    new UTF8Encoding(false));
                App.Log("自动解锁请求已投放 id=" + id + " uid=" + uid);
                return true;
            }
            catch (Exception ex)
            {
                App.Log("写自动解锁请求失败: " + ex.Message);
                return false;
            }
        }

        public static bool AutoReqExists()
        {
            try { return File.Exists(ReqPath); } catch { return false; }
        }

        public static void ClearAutoReq()
        {
            try { if (File.Exists(ReqPath)) File.Delete(ReqPath); }
            catch { }
        }
    }

    // 锁屏解锁组件的"一键安装"逻辑：DLL 内嵌在 exe 里，不需要编译器、不需要脚本
    static class DpapiMachine
    {
        [StructLayout(LayoutKind.Sequential)]
        struct Blob { public int cbData; public IntPtr pbData; }

        [DllImport("crypt32.dll", SetLastError = true, CharSet = CharSet.Unicode)]
        static extern bool CryptProtectData(ref Blob pDataIn, string szDescr, ref Blob pEntropy,
            IntPtr pvReserved, IntPtr pPrompt, int dwFlags, ref Blob pDataOut);

        [DllImport("kernel32.dll")]
        static extern IntPtr LocalFree(IntPtr h);

        public static byte[] Protect(byte[] data)
        {
            Blob inB = new Blob();
            inB.cbData = data.Length;
            inB.pbData = Marshal.AllocHGlobal(data.Length);
            Marshal.Copy(data, 0, inB.pbData, data.Length);

            Blob outB = new Blob();
            Blob entropy = new Blob();   // 空熵，与 DLL 侧一致
            try
            {
                // 4 = CRYPTPROTECT_LOCAL_MACHINE：机器范围，SYSTEM 身份的登录界面也能解开
                if (!CryptProtectData(ref inB, "ControlPhoneUnlock", ref entropy,
                        IntPtr.Zero, IntPtr.Zero, 4, ref outB))
                    throw new Exception("CryptProtectData 失败，错误 " + Marshal.GetLastWin32Error());
                byte[] r = new byte[outB.cbData];
                Marshal.Copy(outB.pbData, r, 0, outB.cbData);
                LocalFree(outB.pbData);
                return r;
            }
            finally { Marshal.FreeHGlobal(inB.pbData); }
        }
    }

    static class Provider
    {
        public const string Clsid = "{7F3E1A24-9C55-4E0B-9B7A-2D1C6B8E4F31}";
        public const string FilterClsid = "{9C1E2B77-4A31-4C0E-8D2A-5F6B9E3A1C48}";
        public static string Dir { get { return TokenIo.Dir; } }
        public static string ResultPath { get { return Path.Combine(Dir, "admin-result.txt"); } }
        public static string SafeFlag { get { return Path.Combine(Dir, "safe.flag"); } }
        public static string InstalledFlag { get { return Path.Combine(Dir, "installed.flag"); } }
        public static string TestPath { get { return Path.Combine(Dir, "NfcCredProviderTest.exe"); } }
        public static string NudgePath { get { return Path.Combine(Dir, "ControlPhoneNudge.exe"); } }
        public const string NudgeTask = "ControlPhone-点一下";
        public static string ProviderKey { get { return @"SOFTWARE\Microsoft\Windows\CurrentVersion\Authentication\Credential Providers\" + Clsid; } }
        public static string ClsidKey { get { return @"SOFTWARE\Classes\CLSID\" + Clsid; } }
        public static string FilterClsidKey { get { return @"SOFTWARE\Classes\CLSID\" + FilterClsid; } }
        public static string FilterKey { get { return @"SOFTWARE\Microsoft\Windows\CurrentVersion\Authentication\Credential Provider Filters\" + FilterClsid; } }

        // 读 cp.log 最后一条「LogonUI 回报结果 0x…」，把凭据提供程序侧的真实 NTSTATUS 交给手机显示
        public static string LastCpStatus()
        {
            try
            {
                string p = Path.Combine(Dir, "cp.log");
                if (!File.Exists(p)) return "";
                string txt = "";
                try { txt = File.ReadAllText(p, Encoding.UTF8); } catch { txt = File.ReadAllText(p); }
                var ms = System.Text.RegularExpressions.Regex.Matches(txt, "回报结果\\s*0x([0-9a-fA-F]{8})");
                if (ms.Count == 0) return "";
                return "0x" + ms[ms.Count - 1].Groups[1].Value.ToUpperInvariant();
            }
            catch { return ""; }
        }

        public static bool IsAdmin()
        {
            try
            {
                var id = System.Security.Principal.WindowsIdentity.GetCurrent();
                var p = new System.Security.Principal.WindowsPrincipal(id);
                return p.IsInRole(System.Security.Principal.WindowsBuiltInRole.Administrator);
            }
            catch { return false; }
        }

        public static bool DllPresent()
        {
            try { return File.Exists(TokenIo.DllPath) && new FileInfo(TokenIo.DllPath).Length > 100000; }
            catch { return false; }
        }

        public static bool Registered()
        {
            try
            {
                using (var k = Registry.LocalMachine.OpenSubKey(ProviderKey)) { return k != null; }
            }
            catch { return false; }
        }

        public static bool FilterRegistered()
        {
            try
            {
                using (var k = Registry.LocalMachine.OpenSubKey(FilterKey)) { return k != null; }
            }
            catch { return false; }
        }

        // 触发 SYSTEM 服务，让它替用户"按一下键盘"把锁屏时钟切到登录表单。
        // 返回：是否真的注入成功（靠 nudge.ok 闭环确认，而不是只看请求发出去）。
        public static bool FireNudge()
        {
            string detail;
            return FireNudgeWait(2600, out detail);
        }

        public static bool FireNudgeWait(int waitMs, out string detail)
        {
            detail = "无";
            try
            {
                if (!File.Exists(NudgePath)) { detail = "工具缺失"; App.Log("点一下工具缺失：" + NudgePath); return false; }
                string req = Path.Combine(Dir, "nudge.req");
                string okFile = Path.Combine(Dir, "nudge.ok");
                try { if (File.Exists(okFile)) File.Delete(okFile); } catch { }
                File.WriteAllText(req, DateTime.Now.ToString("HH:mm:ss.fff"), new UTF8Encoding(false));

                int waited = 0;
                while (waited < waitMs)
                {
                    Thread.Sleep(250); waited += 250;
                    if (File.Exists(okFile))
                    {
                        try
                        {
                            string t = File.ReadAllText(okFile).Trim();
                            detail = t;
                            bool ok = t.IndexOf("ok:", StringComparison.Ordinal) > 0;
                            App.Log("点一下 结果 " + (ok ? "成功" : "失败") + "：" + t);
                            return ok;
                        }
                        catch { }
                    }
                }
                // 请求发出去了但服务没回话 → 服务大概率没跑
                try { if (File.Exists(req)) File.Delete(req); } catch { }
                string svc = NudgeServiceState();
                detail = "服务无响应（" + svc + "）";
                App.Log("点一下 没有回应，服务状态：" + svc);
                DumpSvcLogToMainLog(12);       // 把服务侧日志抄进主日志，用户贴一份就够了
                return false;
            }
            catch (Exception ex) { detail = "异常:" + ex.Message; App.Log("点一下 异常: " + ex.Message); return false; }
        }

        public const string SvcName = "ControlPhoneNudge";
        public const string SvcKey = @"SYSTEM\CurrentControlSet\Services\ControlPhoneNudge";

        // 日志目录：Windows 临时目录下的 ControlPhoneUnlock（托盘与 SYSTEM 服务各写各的进程可见那一个）
        public static string LogDir
        {
            get
            {
                string d = Path.Combine(Path.GetTempPath(), "ControlPhoneUnlock");
                try { Directory.CreateDirectory(d); } catch { }
                return d;
            }
        }
        public static string SvcLogPath { get { return Path.Combine(LogDir, "svc.log"); } }

        // 装/更新"点一下"服务（SYSTEM 常驻）。ImagePath 走本 exe 的 --service 分支。
        // 走 SCM 官方接口（sc create），不再手写注册表 —— 手写那套在目标机上没落下，sc start 直接 1060。
        public static string InstallNudgeService()
        {
            try
            {
                string exe = Application.ExecutablePath;
                string img = (exe.IndexOf(' ') >= 0) ? ("\"" + exe + "\" --service") : (exe + " --service");

                string o1, o2, o3, o4;
                RunShell("sc stop " + SvcName, out o1, 15000);            // 没装时必定失败，忽略
                RunShell("sc delete " + SvcName, out o2, 15000);          // 旧版本先删掉，忽略
                Thread.Sleep(500);

                int rcC = RunShell("sc create " + SvcName + " binPath= \"" + img
                    + "\" start= auto obj= LocalSystem DisplayName= \"ControlPhone 点一下（锁屏唤醒注入）\"", out o3, 20000);
                Thread.Sleep(400);
                int rcS = RunShell("sc start " + SvcName, out o4, 20000);
                Thread.Sleep(1200);

                string t3 = o3.Trim().Replace("\r", " ").Replace("\n", " ");
                string t4 = o4.Trim().Replace("\r", " ").Replace("\n", " ");

                // 回查真实状态，不看命令输出
                if (!NudgeServiceRunning())
                    return "点一下服务启动失败(create=" + rcC + " start=" + rcS + ") "
                        + t3 + " | " + t4 + "；当前状态：" + NudgeServiceState() + "；";
                return "点一下服务 OK（" + NudgeServiceState() + "）；";
            }
            catch (Exception ex) { return "点一下服务 FAIL " + ex.Message + "；"; }
        }

        // 把服务侧 svc.log 的尾巴抄进主日志，省得用户去翻另一个文件
        public static void DumpSvcLogToMainLog(int lines)
        {
            try
            {
                string p = SvcLogPath;
                if (!File.Exists(p)) { App.Log("点一下 svc.log 不存在（服务从没写过东西）"); return; }
                string[] all = File.ReadAllLines(p);
                App.Log("---- svc.log 末尾（共 " + all.Length + " 行）----");
                int from = Math.Max(0, all.Length - lines);
                for (int i = from; i < all.Length; i++) App.Log("svc| " + all[i]);
            }
            catch (Exception ex) { App.Log("读 svc.log 失败：" + ex.Message); }
        }

        // 凭据提供程序（SYSTEM 侧）写的 cp.log，抄一份到主日志：
        // 用户只要贴一份 pc.log，就能看清"SetSelected 有没有 autoLogon=1、GetSerialization 有没有真提交"。
        public static void DumpCpLogToMainLog(int lines)
        {
            try
            {
                string p = Path.Combine(Dir, "cp.log");
                if (!File.Exists(p)) { App.Log("cp.log 不存在（DLL 从没被调用过）"); return; }
                string[] all = File.ReadAllLines(p);
                App.Log("---- cp.log 末尾（共 " + all.Length + " 行）----");
                int from = Math.Max(0, all.Length - lines);
                for (int i = from; i < all.Length; i++) App.Log("cp| " + all[i]);
            }
            catch (Exception ex) { App.Log("读 cp.log 失败：" + ex.Message); }
        }

        public static bool NudgeServiceRunning()
        {
            try
            {
                using (var sc = new ServiceController(SvcName)) { return sc.Status == ServiceControllerStatus.Running; }
            }
            catch { return false; }
        }

        public static string NudgeServiceState()
        {
            try
            {
                using (var sc = new ServiceController(SvcName))
                {
                    return sc.Status.ToString() + "（启动类型 " + sc.StartType.ToString() + "）";
                }
            }
            catch (Exception ex) { return "未安装/查询失败：" + ex.Message; }
        }

        public static void UninstallNudgeService()
        {
            string dummy;
            try { RunShell("sc stop " + SvcName, out dummy, 15000); } catch { }
            Thread.Sleep(600);
            try { RunShell("sc delete " + SvcName, out dummy, 15000); } catch { }
            try { Registry.LocalMachine.DeleteSubKeyTree(SvcKey, false); } catch { }
        }

        public static bool HasPassword()
        {
            try { return File.Exists(TokenIo.CredPath); }
            catch { return false; }
        }

        public static bool Confirmed()
        {
            try { return File.Exists(SafeFlag); }
            catch { return false; }
        }

        public static string StatusText()
        {
            if (!Registered() && !DllPresent())
                return "未启用：锁屏时碰标签只能唤醒屏幕";
            string tail = DllIsCurrent() ? "" : "　【磁盘上的组件是旧版/非内置版，请重新点「启用」】";
            return string.Format("登录界面 {0}　组件 {1}{4}\r\n密码 {2}　{3}",
                Registered() ? "已注册" : "未注册",
                DllPresent() ? "已就位" : "缺失",
                HasPassword() ? "已录入" : "未录入",
                Confirmed() ? "已确认可用" : "待确认（重启后若仍未确认会自动摘除）",
                tail);
        }

        // 磁盘上的 DLL 是否与 exe 内嵌的完全一致（长度 + 逐字节）
        public static bool DllIsCurrent()
        {
            try
            {
                if (!File.Exists(TokenIo.DllPath)) return false;
                var asm = System.Reflection.Assembly.GetExecutingAssembly();
                using (Stream s = asm.GetManifestResourceStream("NfcUnlockCredProvider.dll"))
                {
                    if (s == null) return true;
                    byte[] mem = new byte[s.Length];
                    int got = 0;
                    while (got < mem.Length)
                    {
                        int n = s.Read(mem, got, mem.Length - got);
                        if (n <= 0) break;
                        got += n;
                    }
                    byte[] disk = File.ReadAllBytes(TokenIo.DllPath);
                    if (disk.Length != got) return false;
                    for (int i = 0; i < disk.Length; i++) if (disk[i] != mem[i]) return false;
                    return true;
                }
            }
            catch { return false; }
        }

        // ---------------------------------------------------------------- 提权入口
        public static string RunAdmin(string task)
        {
            if (IsAdmin())
            {
                if (task == "install") return DoInstall();
                if (task == "firewall") return DoFirewall();
                if (task == "uninstall") return DoUninstall();
                if (task == "nudge")
                {
                    string rs = InstallNudgeService();
                    return rs.StartsWith("点一下服务 OK") ? ("OK|" + rs) : ("FAIL|" + rs);
                }
                return "FAIL|未知的管理操作：" + task;
            }

            try { if (File.Exists(ResultPath)) File.Delete(ResultPath); } catch { }
            try
            {
                var psi = new ProcessStartInfo(Application.ExecutablePath, "--admin " + task);
                psi.UseShellExecute = true;
                psi.Verb = "runas";
                psi.WindowStyle = ProcessWindowStyle.Hidden;
                var p = Process.Start(psi);
                if (p == null) return "FAIL|无法启动提权进程";
                if (!p.WaitForExit(90000)) { try { p.Kill(); } catch { } return "FAIL|提权操作超时（90 秒）"; }
            }
            catch (Exception ex)
            {
                return "FAIL|没有拿到管理员权限：" + ex.Message;
            }

            string r = "";
            try { r = File.ReadAllText(ResultPath, Encoding.UTF8).Trim(); } catch { }
            if (string.IsNullOrEmpty(r)) return "FAIL|提权进程没有回报结果";
            return r;
        }

        // ---------------------------------------------------------------- 子进程（管理员）
        public static string DoInstall()
        {
            var log = new StringBuilder();
            try
            {
                if (!Directory.Exists(Dir)) Directory.CreateDirectory(Dir);

                // 1) 释放内嵌的 DLL 与自检工具
                if (!Extract("NfcUnlockCredProvider.dll", TokenIo.DllPath, log))
                    return "FAIL|exe 里没有内嵌 DLL（这个 exe 是用旧参数编的？）";
                Extract("NfcCredProviderTest.exe", TestPath, log);
                // 点屏保小工具：由 SYSTEM 交互任务调用，替用户"按一下键盘"
                Extract("ControlPhoneNudge.exe", NudgePath, log);
                RunHidden("icacls", new string[] { NudgePath, "/inheritance:r",
                    "/grant:r", "SYSTEM:(RX)", "*S-1-5-32-544:(F)", "*S-1-5-32-545:(RX)" });

                // 2) 目录/文件权限（当前用户要能写令牌和密码文件）
                string me = System.Security.Principal.WindowsIdentity.GetCurrent().Name;
                RunHidden("icacls", new string[] { Dir, "/grant:r",
                    "SYSTEM:(OI)(CI)F", "*S-1-5-32-544:(OI)(CI)F", me + ":(OI)(CI)M" });
                RunHidden("icacls", new string[] { TokenIo.DllPath, "/inheritance:r",
                    "/grant:r", "SYSTEM:(RX)", "*S-1-5-32-544:(F)", "*S-1-5-32-545:(RX)" });
                log.Append("权限 OK；");

                // 3) 自检（不碰登录界面，只有通过才写注册表）
                try { if (File.Exists(SafeFlag)) File.Delete(SafeFlag); } catch { }
                try { if (File.Exists(Path.Combine(Dir, "pkgmode.bin"))) File.Delete(Path.Combine(Dir, "pkgmode.bin")); } catch { }

                if (File.Exists(TestPath))
                {
                    string output;
                    int rc = RunAndWait(TestPath, new string[] { TokenIo.DllPath }, 40000, out output);
                    log.Append("自检退出码=" + rc + "；");
                    if (rc != 0)
                        return "FAIL|自检未通过（退出码 " + rc + "）\r\n" + output;
                }

                // 4) 注册表
                using (var ck = Registry.LocalMachine.CreateSubKey(ClsidKey))
                {
                    if (ck == null) return "FAIL|写 CLSID 失败";
                    ck.SetValue("", "ControlPhone NFC 解锁");
                }
                using (var ip = Registry.LocalMachine.CreateSubKey(ClsidKey + @"\InprocServer32"))
                {
                    if (ip == null) return "FAIL|写 InprocServer32 失败";
                    ip.SetValue("", TokenIo.DllPath);
                    ip.SetValue("ThreadingModel", "Apartment");
                }
                using (var pk = Registry.LocalMachine.CreateSubKey(ProviderKey))
                {
                    if (pk == null) return "FAIL|写 Credential Providers 失败";
                    pk.SetValue("", "ControlPhone NFC 解锁");
                }

                // 4b) 凭据筛选器：令牌有效时只留我们的磁贴，等价于 Windows Hello 的"不用人操作就提交"
                using (var ck = Registry.LocalMachine.CreateSubKey(FilterClsidKey))
                {
                    if (ck == null) return "FAIL|写筛选器 CLSID 失败";
                    ck.SetValue("", "ControlPhone NFC 解锁筛选器");
                }
                using (var ip = Registry.LocalMachine.CreateSubKey(FilterClsidKey + @"\InprocServer32"))
                {
                    if (ip == null) return "FAIL|写筛选器 InprocServer32 失败";
                    ip.SetValue("", TokenIo.DllPath);
                    ip.SetValue("ThreadingModel", "Apartment");
                }
                using (var fk = Registry.LocalMachine.CreateSubKey(FilterKey))
                {
                    if (fk == null) return "FAIL|写 Credential Provider Filters 失败";
                    fk.SetValue("", "ControlPhone NFC 解锁筛选器");
                }
                log.Append("注册表 OK（含筛选器）；");

                // 5) 安全网任务：开机 30 秒后若还没"确认可用"就自动摘掉注册
                string safety = Path.Combine(Dir, "安全网.ps1");
                File.WriteAllText(safety, SafetyScript(), new UTF8Encoding(false));
                RunHidden("schtasks", new string[] { "/Create", "/F", "/TN", "ControlPhone-CP-安全网",
                    "/SC", "ONSTART", "/RU", "SYSTEM", "/RL", "HIGHEST", "/DELAY", "0000:30",
                    "/TR", "powershell -NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File \"" + safety + "\"" });
                log.Append("安全网任务 OK；");

                // 5b) 点一下服务：SYSTEM 常驻，收到 nudge.req 就在用户会话的 Winlogon 桌面注入输入
                log.Append(InstallNudgeService());

                // 6) 防火墙放行（手机要能连进来）
                string fw = DoFirewall();
                log.Append(fw.StartsWith("OK|") ? "防火墙已放行；" : ("防火墙 " + fw + "；"));

                File.WriteAllText(InstalledFlag, DateTime.Now.ToString("yyyy-MM-dd HH:mm:ss"), Encoding.UTF8);
                return "OK|" + log.ToString();
            }
            catch (Exception ex)
            {
                return "FAIL|安装异常：" + ex.Message + "\r\n" + log.ToString();
            }
        }

        // 手机连不上最常见的原因就是防火墙没放行：一条 netsh 规则搞定，三个配置文件都放
        public static string DoFirewall()
        {
            try
            {
                int port = App.Cfg.port;
                if (port <= 0 || port > 65535) port = 8769;
                string name = "ControlPhone 解锁服务 " + port;
                string outp;
                RunHidden("netsh", new string[] { "advfirewall", "firewall", "delete", "rule", "name=" + name });
                int rc = RunAndWait("netsh", new string[] { "advfirewall", "firewall", "add", "rule",
                    "name=" + name, "dir=in", "action=allow", "protocol=TCP",
                    "localport=" + port.ToString(), "profile=any" }, 25000, out outp);
                if (rc != 0)
                    return "FAIL|netsh 加规则失败（" + rc + "）：" + outp.Trim();
                RunAndWait("netsh", new string[] { "advfirewall", "firewall", "show", "rule", "name=" + name },
                    15000, out outp);
                if (outp.IndexOf(port.ToString(), StringComparison.Ordinal) < 0)
                    return "FAIL|规则写入后没查到端口 " + port + "，输出：" + outp.Trim();
                return "OK|已放行 入站 TCP " + port.ToString() + "（域/专用/公用 全放），手机可以直连了";
            }
            catch (Exception ex) { return "FAIL|" + ex.Message; }
        }

        public static string DoUninstall()
        {
            try
            {
                try { Registry.LocalMachine.DeleteSubKeyTree(ProviderKey, false); } catch { }
                try { Registry.LocalMachine.DeleteSubKeyTree(ClsidKey, false); } catch { }
                try { Registry.LocalMachine.DeleteSubKeyTree(FilterKey, false); } catch { }
                try { Registry.LocalMachine.DeleteSubKeyTree(FilterClsidKey, false); } catch { }
                RunHidden("schtasks", new string[] { "/Delete", "/F", "/TN", "ControlPhone-CP-安全网" });
                RunHidden("schtasks", new string[] { "/Delete", "/F", "/TN", NudgeTask });
                UninstallNudgeService();
                TryDelete(Path.Combine(Dir, "nudge.req"));
                TryDelete(TokenIo.TokenPath);
                TryDelete(InstalledFlag);
                TryDelete(SafeFlag);
                TryDelete(Path.Combine(Dir, "pkgmode.bin"));
                if (File.Exists(TokenIo.DllPath))
                {
                    string bak = TokenIo.DllPath + ".removed";
                    TryDelete(bak);
                    File.Move(TokenIo.DllPath, bak);
                }
                return "OK|已卸载：注册表、任务、令牌、DLL 都处理了（下次锁屏即恢复原样）";
            }
            catch (Exception ex)
            {
                return "FAIL|卸载异常：" + ex.Message;
            }
        }

        // ---------------------------------------------------------------- 普通权限部分
        public static bool WriteCred(string password, out string msg)
        {
            string secret = App.Cfg.secret;
            if (string.IsNullOrEmpty(secret)) { msg = "共享密钥为空：先在上面的设置里点「生成」再保存"; return false; }
            string uids = (App.Cfg.allowedUids == null) ? "" : string.Join(",", App.Cfg.allowedUids);
            string payload = Environment.UserName + "\n" + Environment.MachineName + "\n" +
                             password + "\n" + secret + "\n" + uids;
            try
            {
                byte[] enc = DpapiMachine.Protect(Encoding.UTF8.GetBytes(payload));
                if (!Directory.Exists(Dir)) Directory.CreateDirectory(Dir);
                File.WriteAllBytes(TokenIo.CredPath, enc);
                RunHidden("icacls", new string[] { TokenIo.CredPath, "/inheritance:r",
                    "/grant:r", "SYSTEM:(F)", "*S-1-5-32-544:(F)" });
                msg = "密码已加密写入（" + enc.Length + " 字节，只有本机 SYSTEM/管理员能解）";
                return true;
            }
            catch (Exception ex) { msg = "写入密码失败：" + ex.Message; return false; }
        }

        public static void Confirm()
        {
            if (!Directory.Exists(Dir)) Directory.CreateDirectory(Dir);
            File.WriteAllText(SafeFlag, DateTime.Now.ToString("yyyy-MM-dd HH:mm:ss"), Encoding.UTF8);
        }

        // ---------------------------------------------------------------- 工具
        static bool Extract(string resName, string dest, StringBuilder log)
        {
            try
            {
                var asm = System.Reflection.Assembly.GetExecutingAssembly();
                using (Stream s = asm.GetManifestResourceStream(resName))
                {
                    if (s == null) return false;
                    using (var fs = new FileStream(dest, FileMode.Create, FileAccess.Write))
                    {
                        byte[] buf = new byte[16384];
                        int n;
                        while ((n = s.Read(buf, 0, buf.Length)) > 0) fs.Write(buf, 0, n);
                    }
                }
                if (log != null) log.Append("释放 " + resName + "(" + new FileInfo(dest).Length + "B)；");
                return true;
            }
            catch (Exception ex)
            {
                if (log != null) log.Append("释放 " + resName + " 失败：" + ex.Message + "；");
                return false;
            }
        }

        static int RunAndWait(string exe, string[] args, int timeoutMs, out string output)
        {
            output = "";
            try
            {
                var psi = new ProcessStartInfo(exe);
                psi.CreateNoWindow = true;
                psi.UseShellExecute = false;
                psi.RedirectStandardOutput = true;
                psi.RedirectStandardError = true;
                psi.StandardOutputEncoding = Encoding.UTF8;
                psi.Arguments = QuoteArgs(args);
                var p = Process.Start(psi);
                if (p == null) return -1;
                var sb = new StringBuilder();
                p.OutputDataReceived += delegate (object o, DataReceivedEventArgs e) { if (e.Data != null) sb.AppendLine(e.Data); };
                p.ErrorDataReceived += delegate (object o, DataReceivedEventArgs e) { if (e.Data != null) sb.AppendLine(e.Data); };
                p.BeginOutputReadLine();
                p.BeginErrorReadLine();
                if (!p.WaitForExit(timeoutMs)) { try { p.Kill(); } catch { } output = sb.ToString() + "\r\n（自检超时）"; return -1; }
                output = sb.ToString();
                return p.ExitCode;
            }
            catch (Exception ex) { output = ex.Message; return -1; }
        }

        // 原样执行一条 cmd 命令行（不做二次引号处理，sc 的参数语法比较挑）
        static int RunShell(string cmdLine, out string output, int timeoutMs)
        {
            output = "";
            try
            {
                var psi = new ProcessStartInfo("cmd.exe");
                psi.CreateNoWindow = true;
                psi.UseShellExecute = false;
                psi.RedirectStandardOutput = true;
                psi.RedirectStandardError = true;
                psi.StandardOutputEncoding = Encoding.UTF8;
                psi.StandardErrorEncoding = Encoding.UTF8;
                psi.Arguments = "/c " + cmdLine;
                var p = Process.Start(psi);
                if (p == null) return -1;
                var sb = new StringBuilder();
                p.OutputDataReceived += delegate (object o, DataReceivedEventArgs e) { if (e.Data != null) sb.AppendLine(e.Data); };
                p.ErrorDataReceived += delegate (object o, DataReceivedEventArgs e) { if (e.Data != null) sb.AppendLine(e.Data); };
                p.BeginOutputReadLine();
                p.BeginErrorReadLine();
                if (!p.WaitForExit(timeoutMs)) { try { p.Kill(); } catch { } output = sb.ToString() + "\r\n（超时）"; return -1; }
                output = sb.ToString();
                return p.ExitCode;
            }
            catch (Exception ex) { output = ex.Message; return -1; }
        }

        static void RunHidden(string exe, string[] args)
        {
            try
            {
                var psi = new ProcessStartInfo(exe);
                psi.CreateNoWindow = true;
                psi.UseShellExecute = false;
                psi.Arguments = QuoteArgs(args);
                var p = Process.Start(psi);
                if (p != null) p.WaitForExit(20000);
            }
            catch { }
        }

        // .NET Framework 的 ProcessStartInfo 没有 ArgumentList，这里自己加引号
        static string QuoteArgs(string[] args)
        {
            if (args == null) return "";
            var sb = new StringBuilder();
            foreach (string a in args)
            {
                if (sb.Length > 0) sb.Append(' ');
                sb.Append('"').Append(a.Replace("\"", "\\\"")).Append('"');
            }
            return sb.ToString();
        }

        static void TryDelete(string path)
        {
            try { if (File.Exists(path)) File.Delete(path); } catch { }
        }

        static string SafetyScript()
        {
            return
                "$dataDir = 'C:\\ProgramData\\ControlPhoneUnlock'\r\n" +
                "$CLSID = '" + Clsid + "'\r\n" +
                "$FCLSID = '" + FilterClsid + "'\r\n" +
                "$safe = Join-Path $dataDir 'safe.flag'\r\n" +
                "$installed = Join-Path $dataDir 'installed.flag'\r\n" +
                "Start-Sleep -Seconds 60\r\n" +
                "if ((Test-Path $installed) -and -not (Test-Path $safe)) {\r\n" +
                "  Remove-Item \"HKLM:\\SOFTWARE\\Microsoft\\Windows\\CurrentVersion\\Authentication\\Credential Providers\\$CLSID\" -Recurse -Force -ErrorAction SilentlyContinue\r\n" +
                "  Remove-Item \"HKLM:\\SOFTWARE\\Microsoft\\Windows\\CurrentVersion\\Authentication\\Credential Provider Filters\\$FCLSID\" -Recurse -Force -ErrorAction SilentlyContinue\r\n" +
                "  Remove-Item \"HKLM:\\SOFTWARE\\Classes\\CLSID\\$CLSID\" -Recurse -Force -ErrorAction SilentlyContinue\r\n" +
                "  Remove-Item \"HKLM:\\SOFTWARE\\Classes\\CLSID\\$FCLSID\" -Recurse -Force -ErrorAction SilentlyContinue\r\n" +
                "  Add-Content (Join-Path $dataDir 'safety.log') (\"[{0}] 未确认可用，已自动摘除注册\" -f (Get-Date -Format 'yyyy-MM-dd HH:mm:ss'))\r\n" +
                "}\r\n";
        }
    }

    // 密码录入对话框
    class PasswordForm : Form
    {
        TextBox txt;
        public string Password { get { return txt.Text; } }

        public PasswordForm()
        {
            Text = "录入这台电脑的开机密码";
            FormBorderStyle = FormBorderStyle.FixedDialog;
            MaximizeBox = false; MinimizeBox = false;
            StartPosition = FormStartPosition.CenterParent;
            ClientSize = new Size(400, 176);
            Font = new Font("Microsoft YaHei UI", 9f);
            BackColor = Color.White;

            var l1 = new Label();
            l1.Text = "账户 " + Environment.MachineName + "\\" + Environment.UserName;
            l1.AutoSize = true; l1.Location = new Point(16, 14);
            l1.ForeColor = Color.FromArgb(60, 66, 82);
            Controls.Add(l1);

            var l2 = new Label();
            l2.Text = "密码只在本机加密保存（DPAPI 机器级），用于锁屏时自动回填；改密码后要重新录入。";
            l2.AutoSize = false; l2.Size = new Size(368, 34);
            l2.Location = new Point(16, 36);
            l2.ForeColor = Color.FromArgb(140, 146, 160);
            Controls.Add(l2);

            txt = new TextBox();
            txt.UseSystemPasswordChar = true;
            txt.Location = new Point(16, 78);
            txt.Size = new Size(368, 26);
            Controls.Add(txt);

            var ok = new Button();
            ok.Text = "确定";
            ok.DialogResult = DialogResult.OK;
            ok.Location = new Point(212, 124);
            ok.Size = new Size(84, 30);
            Controls.Add(ok);

            var cancel = new Button();
            cancel.Text = "取消";
            cancel.DialogResult = DialogResult.Cancel;
            cancel.Location = new Point(302, 124);
            cancel.Size = new Size(84, 30);
            Controls.Add(cancel);

            AcceptButton = ok;
            CancelButton = cancel;
        }
    }

    // 「锁屏免密解锁」向导窗体
    class ProviderForm : Form
    {
        Label lblState;
        Label lblDetail;
        Button btnEnable;
        Button btnRemove;
        Button btnConfirm;

        public ProviderForm()
        {
            Text = "锁屏免密解锁";
            FormBorderStyle = FormBorderStyle.FixedDialog;
            MaximizeBox = false; MinimizeBox = false;
            StartPosition = FormStartPosition.CenterParent;
            ClientSize = new Size(520, 350);
            Font = new Font("Microsoft YaHei UI", 9f);
            BackColor = Color.White;

            var title = new Label();
            title.Text = "碰标签直接解开 Windows 锁屏";
            title.Font = new Font("Microsoft YaHei UI", 11f, FontStyle.Bold);
            title.ForeColor = Color.FromArgb(30, 32, 40);
            title.AutoSize = true;
            title.Location = new Point(18, 16);
            Controls.Add(title);

            lblState = new Label();
            lblState.AutoSize = false;
            lblState.Location = new Point(18, 46);
            lblState.Size = new Size(484, 22);
            lblState.ForeColor = Color.FromArgb(24, 132, 88);
            Controls.Add(lblState);

            lblDetail = new Label();
            lblDetail.AutoSize = false;
            lblDetail.Location = new Point(18, 70);
            lblDetail.Size = new Size(484, 36);
            lblDetail.ForeColor = Color.FromArgb(110, 116, 130);
            Controls.Add(lblDetail);

            var line = new Label();
            line.AutoSize = false;
            line.Location = new Point(18, 112);
            line.Size = new Size(484, 1);
            line.BackColor = Color.FromArgb(232, 235, 240);
            Controls.Add(line);

            var tips = new Label();
            tips.AutoSize = false;
            tips.Location = new Point(18, 124);
            tips.Size = new Size(484, 118);
            tips.ForeColor = Color.FromArgb(130, 136, 150);
            tips.Text = "点「启用 / 更新密码」会依次做四件事：\r\n" +
                "①  录入开机密码，只在本机 DPAPI 加密保存\r\n" +
                "②  释放并注册登录界面组件（会弹一次 UAC 确认）\r\n" +
                "③  先跑自检，不通过就绝不写注册表\r\n" +
                "④  挂安全网：重启后若没「标记确认可用」就自动摘掉";
            Controls.Add(tips);

            btnEnable = new Button();
            btnEnable.Text = "启用 / 更新密码";
            btnEnable.Location = new Point(18, 252);
            btnEnable.Size = new Size(160, 36);
            btnEnable.Click += delegate { OnEnable(); };
            Controls.Add(btnEnable);

            btnConfirm = new Button();
            btnConfirm.Text = "标记确认可用";
            btnConfirm.Location = new Point(186, 252);
            btnConfirm.Size = new Size(132, 36);
            btnConfirm.Click += delegate
            {
                try { Provider.Confirm(); }
                catch (Exception ex) { MessageBox.Show(this, "写入失败：" + ex.Message); }
                Refresh2();
            };
            Controls.Add(btnConfirm);

            btnRemove = new Button();
            btnRemove.Text = "卸载";
            btnRemove.Location = new Point(326, 252);
            btnRemove.Size = new Size(90, 36);
            btnRemove.Click += delegate { OnRemove(); };
            Controls.Add(btnRemove);

            var btnLog = new Button();
            btnLog.Text = "解锁日志";
            btnLog.Location = new Point(18, 304);
            btnLog.Size = new Size(110, 32);
            btnLog.Click += delegate
            {
                string p = Path.Combine(TokenIo.Dir, "cp.log");
                if (!File.Exists(p)) { MessageBox.Show(this, "还没有日志：启用并锁屏解锁一次后才有。"); return; }
                try { Process.Start("notepad.exe", "\"" + p + "\""); } catch { }
            };
            Controls.Add(btnLog);

            var btnClose = new Button();
            btnClose.Text = "关闭";
            btnClose.Location = new Point(392, 304);
            btnClose.Size = new Size(110, 32);
            btnClose.DialogResult = DialogResult.Cancel;
            Controls.Add(btnClose);

            Load += delegate { Refresh2(); };
        }

        void Refresh2()
        {
            if (Provider.Registered() || Provider.DllPresent())
            {
                lblState.Text = "状态：已启用";
                lblState.ForeColor = Color.FromArgb(24, 132, 88);
            }
            else
            {
                lblState.Text = "状态：未启用";
                lblState.ForeColor = Color.FromArgb(190, 90, 40);
            }
            lblDetail.Text = Provider.StatusText();
            btnConfirm.Enabled = Provider.Registered();
        }

        void OnEnable()
        {
            using (var pf = new PasswordForm())
            {
                if (pf.ShowDialog(this) != DialogResult.OK) return;
                if (pf.Password.Length == 0) { MessageBox.Show(this, "密码为空，已取消。"); return; }

                Cursor = Cursors.WaitCursor;
                try
                {
                    string r = Provider.RunAdmin("install");
                    if (!r.StartsWith("OK|"))
                    {
                        MessageBox.Show(this, r.Replace("FAIL|", ""), "启用失败",
                            MessageBoxButtons.OK, MessageBoxIcon.Error);
                        return;
                    }

                    string msg;
                    if (!Provider.WriteCred(pf.Password, out msg))
                    {
                        MessageBox.Show(this, msg, "密码没写进去", MessageBoxButtons.OK, MessageBoxIcon.Warning);
                        return;
                    }

                    Refresh2();
                    MessageBox.Show(this,
                        "已启用。\r\n\r\n现在按 Win+L 锁屏，然后用手机碰一下标签，看看 1~3 秒内能不能回到桌面。\r\n" +
                        "成功之后点一下「标记确认可用」，否则重启后被安全网自动摘掉。",
                        "启用完成", MessageBoxButtons.OK, MessageBoxIcon.Information);
                }
                finally { Cursor = Cursors.Default; }
            }
        }

        void OnRemove()
        {
            if (MessageBox.Show(this, "要把锁屏解锁组件卸掉吗？卸掉后碰标签只能唤醒屏幕。",
                    "确认卸载", MessageBoxButtons.OKCancel, MessageBoxIcon.Question) != DialogResult.OK)
                return;

            Cursor = Cursors.WaitCursor;
            try
            {
                string r = Provider.RunAdmin("uninstall");
                Refresh2();
                MessageBox.Show(this, r.Replace("OK|", "").Replace("FAIL|", ""),
                    r.StartsWith("OK|") ? "已卸载" : "卸载失败", MessageBoxButtons.OK,
                    r.StartsWith("OK|") ? MessageBoxIcon.Information : MessageBoxIcon.Error);
            }
            finally { Cursor = Cursors.Default; }
        }
    }

    class SettingsForm : Form
    {
        NumericUpDown numPort;
        TextBox txtSecret;
        TextBox txtUids;
        CheckBox chkAny;
        CheckBox chkAutoStart;
        Label lblStatus;
        Label lblAddr;
        Label lblHint;
        Button btnSave;
        Button btnLock;
        Button btnLog;
        Button btnProv;
        Button btnFw;
        Label lblProv;

        public SettingsForm()
        {
            Text = "ControlPhone · NFC 解锁电脑（PC 端）";
            FormBorderStyle = FormBorderStyle.FixedSingle;
            MaximizeBox = false;
            StartPosition = FormStartPosition.CenterScreen;
            ClientSize = new Size(492, 516);
            Font = new Font("Microsoft YaHei UI", 9f);
            BackColor = Color.White;
            try { Icon = Icon.ExtractAssociatedIcon(Application.ExecutablePath); } catch { }

            var lblTitle = new Label();
            lblTitle.Text = "把手机碰一下 NFC 标签，就能唤醒/锁定这台电脑";
            lblTitle.Font = new Font("Microsoft YaHei UI", 11f, FontStyle.Bold);
            lblTitle.ForeColor = Color.FromArgb(30, 32, 40);
            lblTitle.AutoSize = true;
            lblTitle.Location = new Point(18, 16);
            Controls.Add(lblTitle);

            lblAddr = new Label();
            lblAddr.AutoSize = false;
            lblAddr.Size = new Size(456, 36);
            lblAddr.ForeColor = Color.FromArgb(90, 96, 112);
            lblAddr.Location = new Point(20, 44);
            Controls.Add(lblAddr);

            AddLabel("监听端口", 86);
            numPort = new NumericUpDown();
            numPort.Minimum = 1;
            numPort.Maximum = 65535;
            numPort.Location = new Point(120, 84);
            numPort.Size = new Size(100, 26);
            numPort.Value = App.Cfg.port;
            Controls.Add(numPort);

            AddLabel("共享密钥", 124);
            txtSecret = new TextBox();
            txtSecret.Location = new Point(120, 122);
            txtSecret.Size = new Size(268, 26);
            txtSecret.Text = App.Cfg.secret;
            Controls.Add(txtSecret);

            var btnGen = new Button();
            btnGen.Text = "生成";
            btnGen.Location = new Point(396, 121);
            btnGen.Size = new Size(74, 27);
            btnGen.Click += delegate { txtSecret.Text = App.NewSecret(); };
            Controls.Add(btnGen);

            AddLabel("标签白名单", 162);
            txtUids = new TextBox();
            txtUids.Multiline = true;
            txtUids.ScrollBars = ScrollBars.Vertical;
            txtUids.Location = new Point(120, 180);
            txtUids.Size = new Size(350, 92);
            var sb = new StringBuilder();
            foreach (string u in App.Cfg.allowedUids) if (!string.IsNullOrEmpty(u)) sb.AppendLine(u.Trim().ToUpperInvariant());
            txtUids.Text = sb.ToString();
            Controls.Add(txtUids);

            var lblUidHint = new Label();
            lblUidHint.Text = "每行一个 UID（大写、无冒号），手机页「学习标签」后会显示";
            lblUidHint.AutoSize = true;
            lblUidHint.ForeColor = Color.FromArgb(120, 126, 140);
            lblUidHint.Location = new Point(120, 276);
            Controls.Add(lblUidHint);

            chkAny = new CheckBox();
            chkAny.Text = "允许任意标签（不校验 UID 白名单）";
            chkAny.Location = new Point(120, 298);
            chkAny.AutoSize = true;
            chkAny.Checked = App.Cfg.allowedUids.Length == 0;
            Controls.Add(chkAny);

            chkAutoStart = new CheckBox();
            chkAutoStart.Text = "开机自动运行（当前用户，启动后只在托盘）";
            chkAutoStart.Location = new Point(120, 322);
            chkAutoStart.AutoSize = true;
            chkAutoStart.Checked = App.AutoStartEnabled();
            Controls.Add(chkAutoStart);

            lblStatus = new Label();
            lblStatus.AutoSize = false;
            lblStatus.Location = new Point(20, 350);
            lblStatus.Size = new Size(452, 22);
            lblStatus.ForeColor = Color.FromArgb(70, 76, 92);
            Controls.Add(lblStatus);

            btnSave = new Button();
            btnSave.Text = "保存并生效";
            btnSave.Location = new Point(20, 378);
            btnSave.Size = new Size(136, 32);
            btnSave.Click += delegate { OnSave(); };
            Controls.Add(btnSave);

            btnLock = new Button();
            btnLock.Text = "锁定电脑";
            btnLock.Location = new Point(164, 378);
            btnLock.Size = new Size(136, 32);
            btnLock.Click += delegate { OnLock(); };
            Controls.Add(btnLock);

            btnLog = new Button();
            btnLog.Text = "查看日志";
            btnLog.Location = new Point(308, 378);
            btnLog.Size = new Size(164, 32);
            btnLog.Click += delegate
            {
                try { Process.Start("notepad.exe", "\"" + App.LogPath + "\""); }
                catch (Exception ex) { MessageBox.Show(this, "打不开日志：" + ex.Message); }
            };
            Controls.Add(btnLog);

            btnProv = new Button();
            btnProv.Text = "锁屏免密解锁…";
            btnProv.Location = new Point(20, 420);
            btnProv.Size = new Size(150, 32);
            btnProv.Click += delegate { using (var pf = new ProviderForm()) pf.ShowDialog(this); RefreshState(); };
            Controls.Add(btnProv);

            lblProv = new Label();
            lblProv.AutoSize = false;
            lblProv.Location = new Point(318, 425);
            lblProv.Size = new Size(174, 22);
            lblProv.ForeColor = Color.FromArgb(140, 146, 160);
            Controls.Add(lblProv);

            btnFw = new Button();
            btnFw.Text = "防火墙放行";
            btnFw.Location = new Point(178, 420);
            btnFw.Size = new Size(130, 32);
            btnFw.Click += delegate
            {
                Cursor = Cursors.WaitCursor;
                try
                {
                    string r = Provider.RunAdmin("firewall");
                    MessageBox.Show(this, r.Replace("OK|", "").Replace("FAIL|", ""),
                        r.StartsWith("OK|") ? "已放行" : "放行失败", MessageBoxButtons.OK,
                        r.StartsWith("OK|") ? MessageBoxIcon.Information : MessageBoxIcon.Error);
                }
                finally { Cursor = Cursors.Default; }
            };
            Controls.Add(btnFw);

            lblHint = new Label();
            lblHint.AutoSize = false;
            lblHint.Location = new Point(20, 462);
            lblHint.Size = new Size(452, 42);
            lblHint.ForeColor = Color.FromArgb(140, 146, 160);
            lblHint.Text = "提示：点「锁屏免密解锁…」，录入密码并启用后，碰标签可以直接解开 Windows 锁屏；" +
                "没启用时只能唤醒屏幕，仍需手动输密码。";
            Controls.Add(lblHint);

            Load += delegate { RefreshState(); };
            FormClosing += OnFormClosing;

            txtUids.Enabled = !chkAny.Checked;
            chkAny.CheckedChanged += delegate { txtUids.Enabled = !chkAny.Checked; };
        }

        void AddLabel(string text, int y)
        {
            var l = new Label();
            l.Text = text;
            l.AutoSize = true;
            l.ForeColor = Color.FromArgb(60, 66, 82);
            l.Location = new Point(20, y + 3);
            Controls.Add(l);
        }

        public void RefreshState()
        {
            string[] ips = App.LocalIPv4();
            var show = new List<string>();
            for (int i = 0; i < ips.Length && i < 3; i++) show.Add(ips[i]);
            string ipText = string.Join(" / ", show.ToArray());
            if (ips.Length > 3) ipText += " 等 " + ips.Length + " 个";
            lblAddr.Text = "本机地址：" + ipText + "　端口 " + App.Cfg.port +
                "\r\n把「手机所在同网段的那个 IP + 端口 + 密钥」填到手机里";
            lblProv.Text = Provider.Registered() ? "锁屏解锁：已启用" : "锁屏解锁：未启用";
            lblProv.ForeColor = Provider.Registered() ? Color.FromArgb(24, 132, 88) : Color.FromArgb(140, 146, 160);
            if (App.Server != null && App.Server.IsRunning)
            {
                string cpState = TokenIo.ProviderInstalled() ? "锁屏解锁 已装" : "锁屏解锁 未装";
                lblStatus.Text = string.Format("状态：运行中　端口 {0}　白名单 {1} 个　会话 {2}　{3}",
                    App.Cfg.port, App.Cfg.allowedUids.Length,
                    Win.SessionState() == "unlocked" ? "已解锁" : "已锁定", cpState);
                lblStatus.ForeColor = Color.FromArgb(24, 132, 88);
            }
            else
            {
                lblStatus.Text = "状态：未运行（点「保存并生效」启动）";
                lblStatus.ForeColor = Color.FromArgb(190, 60, 60);
            }
        }

        void OnSave()
        {
            var uids = new List<string>();
            foreach (string ln in txtUids.Text.Split('\n'))
            {
                string u = ln.Trim().Replace(":", "").Replace(" ", "").ToUpperInvariant();
                if (u.Length > 0 && !uids.Contains(u)) uids.Add(u);
            }
            App.Cfg.port = (int)numPort.Value;
            App.Cfg.secret = txtSecret.Text.Trim();
            if (App.Cfg.secret.Length == 0)
            {
                App.Cfg.secret = App.NewSecret();
                txtSecret.Text = App.Cfg.secret;
            }
            App.Cfg.allowedUids = chkAny.Checked ? new string[0] : uids.ToArray();
            App.Cfg.windowSec = App.Cfg.windowSec <= 0 ? 60 : App.Cfg.windowSec;
            try { App.SaveConfig(); }
            catch (Exception ex) { MessageBox.Show(this, "保存 config.json 失败：" + ex.Message); return; }

            try { App.SetAutoStart(chkAutoStart.Checked); }
            catch (Exception ex) { MessageBox.Show(this, "设置开机自启失败：" + ex.Message); }

            if (App.Server != null) App.Server.Stop();
            App.Server = new UnlockServer();
            string err = App.Server.Start();
            if (err != null)
            {
                MessageBox.Show(this, err + "\r\n\r\n换个端口再试，或在防火墙放行该端口。", "启动失败",
                    MessageBoxButtons.OK, MessageBoxIcon.Warning);
            }
            RefreshState();
            if (App.NotifyStateHook != null) App.NotifyStateHook();
        }


        void OnLock()
        {
            if (MessageBox.Show(this, "马上锁定这台电脑？", "锁定", MessageBoxButtons.OKCancel,
                MessageBoxIcon.Question) != DialogResult.OK) return;
            Win.LockWorkStation();
        }

        void OnFormClosing(object sender, FormClosingEventArgs e)
        {
            // 点 X 只隐藏到托盘，不真退出
            if (e.CloseReason == CloseReason.UserClosing)
            {
                e.Cancel = true;
                Hide();
            }
        }
    }

    class TrayApp : ApplicationContext
    {
        NotifyIcon icon;
        SettingsForm form;
        ToolStripMenuItem miState;
        ToolStripMenuItem miAuto;
        bool exited;

        public TrayApp(bool showSettings)
        {
            var menu = new ContextMenuStrip();
            menu.Font = new Font("Microsoft YaHei UI", 9f);

            miState = new ToolStripMenuItem("状态：启动中…");
            miState.Enabled = false;
            menu.Items.Add(miState);
            menu.Items.Add(new ToolStripSeparator());

            var miOpen = new ToolStripMenuItem("打开设置");
            miOpen.Click += delegate { ShowSettings(); };
            menu.Items.Add(miOpen);

            var miCopy = new ToolStripMenuItem("复制密钥到剪贴板");
            miCopy.Click += delegate
            {
                try { Clipboard.SetText(App.Cfg.secret); ShowBalloon("已复制", "密钥已放进剪贴板，粘贴到手机里即可"); }
                catch (Exception ex) { MessageBox.Show("复制失败：" + ex.Message); }
            };
            menu.Items.Add(miCopy);

            var miLock = new ToolStripMenuItem("锁定电脑");
            miLock.Click += delegate { Win.LockWorkStation(); };
            menu.Items.Add(miLock);

            var miLog = new ToolStripMenuItem("查看日志");
            miLog.Click += delegate
            {
                try { Process.Start("notepad.exe", "\"" + App.LogPath + "\""); }
                catch (Exception ex) { MessageBox.Show("打不开日志：" + ex.Message); }
            };
            menu.Items.Add(miLog);


            miAuto = new ToolStripMenuItem("开机自动运行");
            miAuto.CheckOnClick = true;
            miAuto.Checked = App.AutoStartEnabled();
            miAuto.Click += delegate
            {
                try { App.SetAutoStart(miAuto.Checked); }
                catch (Exception ex)
                {
                    miAuto.Checked = !miAuto.Checked;
                    MessageBox.Show("设置开机自启失败：" + ex.Message);
                }
            };
            menu.Items.Add(miAuto);

            menu.Items.Add(new ToolStripSeparator());

            var miExit = new ToolStripMenuItem("退出");
            miExit.Click += delegate { ExitApp(); };
            menu.Items.Add(miExit);

            icon = new NotifyIcon();
            try { icon.Icon = Icon.ExtractAssociatedIcon(Application.ExecutablePath); }
            catch { icon.Icon = SystemIcons.Application; }
            icon.Text = "ControlPhone 解锁服务";
            icon.ContextMenuStrip = menu;
            icon.Visible = true;
            icon.DoubleClick += delegate { ShowSettings(); };

            App.LogHook = delegate(string line)
            {
                // 只把 unlock/lock/拒绝 这类关键行反映到托盘提示里，避免刷屏
            };
            App.NotifyStateHook = delegate { if (form != null) form.RefreshState(); };

            App.Server = new UnlockServer();
            string err = App.Server.Start();
            if (err != null)
            {
                App.Log("启动失败：" + err);
                icon.ShowBalloonTip(4000, "启动失败", err, ToolTipIcon.Error);
            }
            else
            {
                icon.ShowBalloonTip(3000, "ControlPhone 解锁服务已启动",
                    string.Format("端口 {0}，双击托盘图标可打开设置", App.Cfg.port), ToolTipIcon.Info);
            }

            RefreshState();

            // 后台静默自查：只写日志，不弹框（界面保持干净）
            var chk = new System.Windows.Forms.Timer();
            chk.Interval = 1500;
            chk.Tick += delegate
            {
                chk.Stop();
                chk.Dispose();
                try
                {
                    App.Log("自查：点一下服务=" + Provider.NudgeServiceState()
                        + "；已注册=" + Provider.Registered()
                        + "；DLL与内置一致=" + Provider.DllIsCurrent());

                    // 换了新版 exe 但没手点「启用」→ 组件还是旧的，自动提交逻辑等于没装。
                    // 这里在启动时（会话是解锁的）自动补装一次；只需要过一次 UAC。
                    if (TokenIo.ProviderInstalled() && !Provider.DllIsCurrent())
                    {
                        App.Log("组件与内置不一致 → 自动补装解锁组件（会弹一次 UAC）");
                        var th = new Thread(delegate()
                        {
                            try
                            {
                                string rs = Provider.RunAdmin("install");
                                App.Log("自动补装结果：" + rs.Replace("\r\n", " ").Replace("\n", " "));
                            }
                            catch (Exception ex) { App.Log("自动补装异常：" + ex.Message); }
                        });
                        th.IsBackground = true;
                        th.Start();
                    }
                }
                catch { }
            };
            chk.Start();

            if (showSettings) ShowSettings();
        }

        public void RefreshState()
        {
            bool run = App.Server != null && App.Server.IsRunning;
            miState.Text = run
                ? string.Format("运行中 · 端口 {0} · 白名单 {1} 个", App.Cfg.port, App.Cfg.allowedUids.Length)
                : "未运行（端口被占用？）";
            miAuto.Checked = App.AutoStartEnabled();
            icon.Text = run
                ? string.Format("ControlPhone 解锁服务 · {0}", App.Cfg.port)
                : "ControlPhone 解锁服务 · 已停止";
            if (form != null) form.RefreshState();
        }

        void ShowBalloon(string title, string text)
        {
            icon.ShowBalloonTip(2500, title, text, ToolTipIcon.Info);
        }

        void ShowSettings()
        {
            if (form == null || form.IsDisposed)
            {
                form = new SettingsForm();
            }
            form.Show();
            if (form.WindowState == FormWindowState.Minimized) form.WindowState = FormWindowState.Normal;
            form.Activate();
            form.RefreshState();
        }

        void ExitApp()
        {
            exited = true;
            try { if (App.Server != null) App.Server.Stop(); } catch { }
            icon.Visible = false;
            icon.Dispose();
            if (form != null) { form.Dispose(); form = null; }
            ExitThread();
        }
    }

    static class Program
    {
        [STAThread]
        static void Main(string[] args)
        {
            // 提权子进程：只做一件事，做完写结果文件就退出（不建托盘、不占端口）
            if (args.Length >= 2 && args[0].ToLowerInvariant() == "--admin")
            {
                string task = args[1].ToLowerInvariant();
                string result;
                try
                {
                    if (task == "install") result = Provider.DoInstall();
                    else if (task == "firewall") result = Provider.DoFirewall();
                    else if (task == "nudge")
                    {
                        string r = Provider.InstallNudgeService();
                        result = r.StartsWith("点一下服务 OK") ? ("OK|" + r) : ("FAIL|" + r);
                    }
                    else if (task == "uninstall") result = Provider.DoUninstall();
                    else result = "FAIL|未知的管理操作：" + task;
                }
                catch (Exception ex) { result = "FAIL|" + ex.Message; }
                try
                {
                    if (!Directory.Exists(Provider.Dir)) Directory.CreateDirectory(Provider.Dir);
                    File.WriteAllText(Provider.ResultPath, result, new UTF8Encoding(false));
                }
                catch { }
                return;
            }

            // SYSTEM 服务子进程：只负责"替用户按一下键盘"（在用户会话的 Winlogon 桌面注入输入）
            if (args.Length >= 1 && args[0].ToLowerInvariant() == "--service")
            {
                try { App.Init(); } catch { }
                NudgeSvc.SvcLog("服务进程启动，参数 " + string.Join(" ", args));
                try { ServiceBase.Run(new NudgeSvc()); }
                catch (Exception ex)
                {
                    NudgeSvc.SvcLog("ServiceBase.Run 失败（不是由 SCM 拉起？）" + ex.Message);
                }
                return;
            }

            bool createdNew = false;
            Mutex mutex = null;
            try { mutex = new Mutex(true, "Global\\ControlPhonePcUnlock", out createdNew); }
            catch { createdNew = true; }

            if (!createdNew)
            {
                MessageBox.Show("ControlPhone 解锁服务已经在托盘里运行了。\r\n双击右下角的小图标即可打开设置。",
                    "已经在运行", MessageBoxButtons.OK, MessageBoxIcon.Information);
                return;
            }

            Application.EnableVisualStyles();
            Application.SetCompatibleTextRenderingDefault(false);

            App.Init();
            bool hadConfig = App.ConfigExisted();
            App.Cfg = App.LoadConfig();
            if (!hadConfig)
            {
                try { App.SaveConfig(); } catch { }
            }

            bool trayOnly = false;
            foreach (string a in args)
            {
                string s = a.ToLowerInvariant();
                if (s == "--tray" || s == "/tray" || s == "-tray") trayOnly = true;
            }

            Application.Run(new TrayApp(!trayOnly));

            GC.KeepAlive(mutex);
        }
    }

    // ── SYSTEM 服务：把"按一下键盘"这件事替用户做掉 ────────────────────────────────
    // 为什么需要它：锁屏时当前输入桌面是 Winlogon，普通用户进程切不过去（实测 SetThreadDesktop 失败）。
    // 本服务以 SYSTEM 身份运行在 session 0，收到请求后复制 session 1 里 winlogon.exe 的令牌，
    // 以 WinSta0\Winlogon 桌面在用户会话里拉起 ControlPhoneNudge.exe 注入空格 + 唤醒显示器。
    public class NudgeSvc : ServiceBase
    {
        private Thread _t;
        private volatile bool _run;

        public NudgeSvc() { ServiceName = "ControlPhoneNudge"; CanStop = true; CanShutdown = true; }

        // 服务侧独立日志：不依赖 App.LogPath，写到 Windows 临时目录下的 svc.log
        public static void SvcLog(string msg)
        {
            try
            {
                string p = Path.Combine(Provider.Dir, "svc.log");
                if (File.Exists(p) && new FileInfo(p).Length > 200 * 1024)
                {
                    try { File.Delete(p); } catch { }
                }
                File.AppendAllText(p, DateTime.Now.ToString("yyyy-MM-dd HH:mm:ss") + " " + msg + "\r\n", new UTF8Encoding(false));
            }
            catch { }
        }

        protected override void OnStart(string[] args)
        {
            SvcLog("OnStart 进入");
            _run = true;
            _t = new Thread(Loop);
            _t.IsBackground = true;
            _t.Start();
            SvcLog("OnStart 完成，轮询线程已起");
        }

        protected override void OnStop()
        {
            SvcLog("OnStop");
            _run = false;
        }

        private void Loop()
        {
            string req = Path.Combine(Provider.Dir, "nudge.req");
            SvcLog("轮询开始，监听 " + req + "，目录存在=" + Directory.Exists(Provider.Dir));
            while (_run)
            {
                try
                {
                    if (File.Exists(req))
                    {
                        SvcLog("收到 nudge.req");
                        try { File.Delete(req); }
                        catch (Exception ex) { SvcLog("删 req 失败：" + ex.Message); }
                        bool ok = Injector.Nudge();
                        SvcLog("注入结果 = " + ok);
                    }
                }
                catch (Exception ex) { SvcLog("轮询异常：" + ex.Message + " @ " + ex.StackTrace); }
                Thread.Sleep(250);
            }
            SvcLog("轮询结束");
        }
    }

    public static class Injector
    {
        [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
        public struct STARTUPINFO
        {
            public int cb;
            public string lpReserved;
            public string lpDesktop;
            public string lpTitle;
            public int dwX, dwY, dwXSize, dwYSize, dwXCountChars, dwYCountChars, dwFillAttribute, dwFlags;
            public short wShowWindow, cbReserved2;
            public IntPtr lpReserved2, hStdInput, hStdOutput, hStdError;
        }

        [StructLayout(LayoutKind.Sequential)]
        public struct PROCESS_INFORMATION
        {
            public IntPtr hProcess, hThread;
            public int dwProcessId, dwThreadId;
        }

        [StructLayout(LayoutKind.Sequential)]
        public struct SECURITY_ATTRIBUTES
        {
            public int nLength;
            public IntPtr lpSecurityDescriptor;
            public int bInheritHandle;
        }

        [StructLayout(LayoutKind.Sequential)]
        public struct TOKEN_PRIVILEGES1
        {
            public int PrivilegeCount;
            public long Luid;
            public int Attributes;
        }

        [DllImport("kernel32.dll")] static extern uint WTSGetActiveConsoleSessionId();
        [DllImport("advapi32.dll", SetLastError = true)]
        static extern bool OpenProcessToken(IntPtr h, uint acc, out IntPtr tok);
        [DllImport("advapi32.dll", SetLastError = true)]
        static extern bool DuplicateTokenEx(IntPtr existing, uint acc, IntPtr attrs, int impLevel, int type, out IntPtr tok);
        [DllImport("advapi32.dll", SetLastError = true)]
        static extern bool CreateProcessAsUser(IntPtr tok, string app, string cmd, IntPtr pa, IntPtr ta,
            bool inherit, uint flags, IntPtr env, string cwd, ref STARTUPINFO si, out PROCESS_INFORMATION pi);
        [DllImport("advapi32.dll", SetLastError = true)]
        static extern bool LookupPrivilegeValue(string sys, string name, out long luid);
        [DllImport("advapi32.dll", SetLastError = true)]
        static extern bool AdjustTokenPrivileges(IntPtr tok, bool dis, ref TOKEN_PRIVILEGES1 np, int len, IntPtr prev, IntPtr ret);
        [DllImport("kernel32.dll")] static extern IntPtr OpenProcess(uint acc, bool inherit, int pid);
        [DllImport("kernel32.dll")] static extern bool CloseHandle(IntPtr h);

        // 把失败原因也写进 nudge.ok，托盘就能显示出来（不然调用方只看到"没有回应"）
        private static void WriteResult(string msg)
        {
            try
            {
                File.WriteAllText(Path.Combine(Provider.Dir, "nudge.ok"),
                    DateTime.Now.ToString("yyyy-MM-dd HH:mm:ss") + " " + msg, new UTF8Encoding(false));
            }
            catch { }
        }

        public static bool Nudge()
        {
            NudgeSvc.SvcLog("Nudge 开始");
            try
            {
                EnablePrivs();
                uint sid = WTSGetActiveConsoleSessionId();
                NudgeSvc.SvcLog("活动会话 id = " + sid);
                if (sid == 0xFFFFFFFF) { NudgeSvc.SvcLog("拿不到活动会话"); WriteResult("fail:no-console-session"); return false; }

                int pid = 0;
                foreach (Process p in Process.GetProcessesByName("winlogon"))
                {
                    NudgeSvc.SvcLog("发现 winlogon pid=" + p.Id + " 会话=" + p.SessionId);
                    if (pid == 0 && p.SessionId == (int)sid) pid = p.Id;
                }
                if (pid == 0) { NudgeSvc.SvcLog("会话 " + sid + " 里找不到 winlogon"); WriteResult("fail:no-winlogon"); return false; }

                IntPtr hp = OpenProcess(0x0400 /*QUERY_INFORMATION*/, false, pid);
                if (hp == IntPtr.Zero)
                {
                    int e = Marshal.GetLastWin32Error();
                    NudgeSvc.SvcLog("OpenProcess 失败 err=" + e);
                    WriteResult("fail:OpenProcess err=" + e);
                    return false;
                }
                IntPtr tok, dup;
                if (!OpenProcessToken(hp, 0x0002 | 0x0008 /*DUPLICATE|QUERY*/, out tok))
                {
                    int e = Marshal.GetLastWin32Error();
                    CloseHandle(hp);
                    NudgeSvc.SvcLog("OpenProcessToken 失败 err=" + e);
                    WriteResult("fail:OpenProcessToken err=" + e);
                    return false;
                }
                bool ok = DuplicateTokenEx(tok, 0x000F01FF, IntPtr.Zero, 2 /*Impersonation*/, 1 /*Primary*/, out dup);
                int edup = Marshal.GetLastWin32Error();
                CloseHandle(tok); CloseHandle(hp);
                if (!ok)
                {
                    NudgeSvc.SvcLog("DuplicateTokenEx 失败 err=" + edup);
                    WriteResult("fail:DuplicateTokenEx err=" + edup);
                    return false;
                }

                STARTUPINFO si = new STARTUPINFO();
                si.cb = Marshal.SizeOf(typeof(STARTUPINFO));
                si.lpDesktop = "WinSta0\\Winlogon";
                PROCESS_INFORMATION pi;
                string app = Provider.NudgePath;
                string cmd = "\"" + app + "\" 2200";
                bool created = CreateProcessAsUser(dup, app, cmd, IntPtr.Zero, IntPtr.Zero, false, 0x00000010 /*NEW_CONSOLE*/, IntPtr.Zero,
                    Path.GetDirectoryName(app), ref si, out pi);
                int err = Marshal.GetLastWin32Error();
                if (!created)
                {
                    // 备用：CreateProcessWithTokenW（依赖 SeImpersonatePrivilege）
                    NudgeSvc.SvcLog("CreateProcessAsUser 失败 err=" + err + "，改试 CreateProcessWithTokenW");
                    created = CreateProcessWithTokenW(dup, 0 /*LOGON_WITH_PROVIDER*/, app, cmd, 0x00000010, IntPtr.Zero,
                        Path.GetDirectoryName(app), ref si, out pi);
                    err = Marshal.GetLastWin32Error();
                }
                CloseHandle(dup);
                if (!created)
                {
                    NudgeSvc.SvcLog("CreateProcess 最终失败 err=" + err);
                    WriteResult("fail:CreateProcess err=" + err);
                    return false;
                }

                CloseHandle(pi.hThread);
                CloseHandle(pi.hProcess);
                NudgeSvc.SvcLog("已在会话 " + sid + " 的 Winlogon 桌面拉起注入进程 pid=" + pi.dwProcessId);
                WriteResult("ok:injected pid=" + pi.dwProcessId + " " + DateTime.Now.ToString("HH:mm:ss.fff"));
                return true;
            }
            catch (Exception ex)
            {
                NudgeSvc.SvcLog("Nudge 异常: " + ex.Message + " @ " + ex.StackTrace);
                WriteResult("fail:exception " + ex.Message);
                return false;
            }
        }

        [DllImport("advapi32.dll", SetLastError = true, CharSet = CharSet.Unicode)]
        static extern bool CreateProcessWithTokenW(IntPtr tok, int logonFlags, string app, string cmd,
            uint flags, IntPtr env, string cwd, ref STARTUPINFO si, out PROCESS_INFORMATION pi);

        // SYSTEM 调用 CreateProcessAsUser 需要这三样被"启用"，光有 SID 不够
        private static void EnablePrivs()
        {
            string[] names = { "SeDebugPrivilege", "SeAssignPrimaryTokenPrivilege", "SeIncreaseQuotaPrivilege", "SeImpersonatePrivilege" };
            IntPtr tok;
            if (!OpenProcessToken(Process.GetCurrentProcess().Handle, 0x0020 | 0x0008, out tok))
            {
                NudgeSvc.SvcLog("EnablePrivs: OpenProcessToken 失败");
                return;
            }
            foreach (string n in names)
            {
                long luid;
                if (!LookupPrivilegeValue(null, n, out luid)) { NudgeSvc.SvcLog("查不到特权 " + n); continue; }
                TOKEN_PRIVILEGES1 tp = new TOKEN_PRIVILEGES1();
                tp.PrivilegeCount = 1; tp.Luid = luid; tp.Attributes = 0x00000002;
                bool ok = AdjustTokenPrivileges(tok, false, ref tp, 0, IntPtr.Zero, IntPtr.Zero);
                int e = Marshal.GetLastWin32Error();
                NudgeSvc.SvcLog("启用特权 " + n + " -> " + ok + " err=" + e);
            }
            CloseHandle(tok);
        }

        private static void EnableDebug() { EnablePrivs(); }
    }
}

