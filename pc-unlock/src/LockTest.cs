// ControlPhone 锁屏自检：一键验证"碰卡请求 → 凭据提供程序自动提交"这条链
// 不碰手机、不需要手机连电脑，直接在电脑上模拟一次碰卡请求。
// 判"锁没锁"放弃 OpenInputDesktop（锁屏时会误报 Default），改用 WTS 会话标志（SessionFlags）。
// 左键=锁屏后立刻投请求；右键=锁屏干等 4 秒再投（模拟手机慢一拍的真实时序）。
using System;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.Runtime.InteropServices;
using System.Text;
using System.Threading;
using System.Windows.Forms;

static class P
{
    public static readonly string Dir = @"C:\ProgramData\ControlPhoneUnlock";
    public static readonly string ReqFile = Path.Combine(Dir, "auto.req");
    public static readonly string TokenFile = Path.Combine(Dir, "token.bin");
    static readonly string CpLog = Path.Combine(Dir, "cp.log");
    static readonly string DllPath = Path.Combine(Dir, "NfcUnlockCredProvider.dll");

    [DllImport("user32.dll")] static extern IntPtr OpenInputDesktop(uint f, bool inherit, uint access);
    [DllImport("user32.dll")] static extern bool CloseDesktop(IntPtr h);
    [DllImport("user32.dll")] static extern bool GetUserObjectInformation(IntPtr h, int idx, StringBuilder info, uint len, out uint need);
    [DllImport("user32.dll")] public static extern bool LockWorkStation();

    [DllImport("wtsapi32.dll", SetLastError = true, CharSet = CharSet.Unicode)]
    static extern bool WTSQuerySessionInformationW(IntPtr server, uint session, int wtsClass, out IntPtr buf, out uint bytes);
    [DllImport("wtsapi32.dll")] static extern void WTSFreeMemory(IntPtr p);

    // WTSQuerySessionInformation(WTSSessionInfoEx=25) → WTSINFOEX，实测布局（Level 后面有 4 字节对齐填充）：
    //   @0 Level=1 / @4 填充=0 / @8 SessionId / @12 SessionState / @16 SessionFlags / @20 WinStationName
    // SessionFlags：0=锁定，1=未锁（WTS_SESSIONSTATE_LOCK/UNLOCK 的历史反直觉取值）。
    // 老代码读 @12 拿到的是 SessionState（活跃会话恒为 0=WTSActive），于是永远判成 locked。
    public static int WtsFlags()
    {
        IntPtr b = IntPtr.Zero; uint n = 0;
        try
        {
            if (!WTSQuerySessionInformationW(IntPtr.Zero, 0xFFFFFFFF, 25, out b, out n) || b == IntPtr.Zero) return -2;
            if (n < 24) return -3;
            if (Marshal.ReadInt32(b, 0) != 1) return -4;
            int off = FlagsOffset(b);
            if (off < 0) return -5;
            int f = Marshal.ReadInt32(b, off);
            return (f == 0 || f == 1) ? f : -6;
        }
        catch { return -9; }
        finally { if (b != IntPtr.Zero) WTSFreeMemory(b); }
    }

    // 用本机当前会话号反推 SessionFlags 在结构里的偏移（兼容有无对齐填充两种布局）
    static int FlagsOffset(IntPtr b)
    {
        int cur = (int)WTSGetActiveConsoleSessionId();
        if (Marshal.ReadInt32(b, 8) == cur) return 16;   // 有填充：SessionId@8，Flags@16
        if (Marshal.ReadInt32(b, 4) == cur) return 12;   // 无填充：SessionId@4，Flags@12（极端情况）
        return -1;
    }

    [DllImport("kernel32.dll")]
    static extern uint WTSGetActiveConsoleSessionId();

    // 旧判法（OpenInputDesktop 桌面名），留着当对照
    public static string OldState()
    {
        IntPtr h = OpenInputDesktop(0, false, 0x0001);
        if (h == IntPtr.Zero) return "locked";
        try
        {
            var sb = new StringBuilder(256);
            uint need = 0;
            if (!GetUserObjectInformation(h, 2, sb, (uint)(sb.Capacity * sizeof(char)), out need)) return "locked";
            return sb.ToString() == "Default" ? "unlocked" : "locked";
        }
        finally { CloseDesktop(h); }
    }

    public static string Both()
    {
        int f = WtsFlags();
        string w = f == 0 ? "locked" : (f == 1 ? "unlocked" : "flags=" + f);
        return "WTS=" + w + "(flags=" + f + ") / 旧判=" + OldState();
    }

    public static bool Locked()
    {
        int f = WtsFlags();
        if (f == 0) return true;       // WTS 说锁着
        if (f == 1) return false;      // WTS 说没锁
        return OldState() == "locked"; // WTS 读数异常时退回旧判法
    }

    public static string DllInfo()
    {
        if (!File.Exists(DllPath)) return "组件 DLL 不存在";
        var fi = new FileInfo(DllPath);
        string hash = Sha(File.ReadAllBytes(DllPath));
        string embedded = "-";
        try
        {
            var asm = System.Reflection.Assembly.GetExecutingAssembly();
            using (Stream s = asm.GetManifestResourceStream("NfcUnlockCredProvider.dll"))
            {
                if (s != null)
                {
                    byte[] b = new byte[s.Length];
                    int got = 0;
                    while (got < b.Length) { int n = s.Read(b, got, b.Length - got); if (n <= 0) break; got += n; }
                    embedded = Sha(b);
                }
            }
        }
        catch { }
        bool same = embedded != "-" && embedded == hash;
        return string.Format("{0} 字节，修改 {1}，SHA256 {2}\r\n与新版一致：{3}",
            fi.Length, fi.LastWriteTime.ToString("yyyy-MM-dd HH:mm:ss"), hash.Substring(0, 16) + "…", same ? "是" : "否（请先跑 1.5.3 让它自动补装，或点一次『启用』）");
    }

    static string Sha(byte[] b)
    {
        using (var sha = System.Security.Cryptography.SHA256.Create())
        {
            byte[] h = sha.ComputeHash(b);
            var sb = new StringBuilder();
            foreach (byte x in h) sb.Append(x.ToString("x2"));
            return sb.ToString().ToUpperInvariant();
        }
    }

    public static string CpTail(int lines)
    {
        try
        {
            if (!File.Exists(CpLog)) return "cp.log 不存在（DLL 从没被 LogonUI 调用过）";
            string[] all = File.ReadAllLines(CpLog, Encoding.UTF8);
            var sb = new StringBuilder();
            int from = Math.Max(0, all.Length - lines);
            for (int i = from; i < all.Length; i++) sb.AppendLine(all[i]);
            return sb.ToString();
        }
        catch (Exception ex) { return "读 cp.log 失败：" + ex.Message; }
    }

    static readonly string NudgeReq = Path.Combine(Dir, "nudge.req");
    public static void FireNudge()
    {
        try { File.WriteAllText(NudgeReq, DateTime.Now.ToString("HH:mm:ss.fff"), new UTF8Encoding(false)); } catch { }
    }

    public static void WriteReq()
    {
        long id = (DateTime.Now.Ticks / TimeSpan.TicksPerMillisecond) * 10 + 7;
        string body = "id=" + id + "\nts=" + (DateTime.UtcNow - new DateTime(1970, 1, 1)).TotalSeconds.ToString("0") + "\nuid=selftest\n";
        File.WriteAllText(ReqFile, body, new UTF8Encoding(false));
    }
}

class LockTestForm : Form
{
    RichTextBox box;
    Button runBtn, slowBtn, slowNudgeBtn, stateBtn, logBtn, copyBtn;
    string lastReport = "";

    public LockTestForm()
    {
        Text = "ControlPhone · 锁屏自检（模拟一次碰卡）";
        ClientSize = new Size(760, 560);
        StartPosition = FormStartPosition.CenterScreen;
        Font = new Font("Microsoft YaHei UI", 9F);

        var head = new Label();
        head.Text = "左=锁屏后立刻投请求；右=锁屏干等 4 秒再投（模拟手机慢一拍，最接近真实碰卡）。\r\n"
                  + "判锁改用 WTS 会话标志，同时打印旧判法做对照。";
        head.AutoSize = false;
        head.Bounds = new Rectangle(12, 10, 736, 48);
        Controls.Add(head);

        runBtn = new Button();
        runBtn.Text = "立即：锁屏 + 投请求";
        runBtn.Bounds = new Rectangle(8, 62, 140, 34);
        runBtn.Click += delegate { StartTest(1, false); };
        Controls.Add(runBtn);

        slowBtn = new Button();
        slowBtn.Text = "慢一拍：锁屏 4 秒后再投";
        slowBtn.Bounds = new Rectangle(154, 62, 160, 34);
        slowBtn.Click += delegate { StartTest(4000, false); };
        Controls.Add(slowBtn);

        slowNudgeBtn = new Button();
        slowNudgeBtn.Text = "慢一拍+点一下（托盘同款）";
        slowNudgeBtn.Bounds = new Rectangle(320, 62, 190, 34);
        slowNudgeBtn.Click += delegate { StartTest(4000, true); };
        Controls.Add(slowNudgeBtn);

        stateBtn = new Button();
        stateBtn.Text = "只看状态";
        stateBtn.Bounds = new Rectangle(516, 62, 90, 34);
        stateBtn.Click += delegate { box.Text = "当前：\r\n" + P.Both() + "\r\n\r\n【组件】\r\n" + P.DllInfo(); };
        Controls.Add(stateBtn);

        logBtn = new Button();
        logBtn.Text = "看组件+日志";
        logBtn.Bounds = new Rectangle(614, 62, 100, 34);
        logBtn.Click += delegate
        {
            box.Text = "【组件】\r\n" + P.DllInfo() + "\r\n\r\n当前：" + P.Both() + "\r\n\r\n【cp.log 末尾】\r\n" + P.CpTail(40);
        };
        Controls.Add(logBtn);

        copyBtn = new Button();
        copyBtn.Text = "复制";
        copyBtn.Bounds = new Rectangle(720, 62, 34, 34);
        copyBtn.Click += delegate { if (lastReport.Length > 0) Clipboard.SetText(lastReport); };
        Controls.Add(copyBtn);

        box = new RichTextBox();
        box.Bounds = new Rectangle(12, 104, 736, 444);
        box.ReadOnly = true;
        box.Font = new Font("Consolas", 9F);
        box.WordWrap = false;
        Controls.Add(box);

        box.Text = "【组件】\r\n" + P.DllInfo() + "\r\n\r\n当前：" + P.Both() + "\r\n\r\n准备就绪。";
    }

    void StartTest(int delayMs, bool doNudge)
    {
        // 先把上一轮留下的 auto.req / 令牌 / 失败标记清干净，否则它会在"干等 4 秒"里
        // 把锁屏提前解开，让"慢一拍"实验变成假阳性。
        try { File.Delete(P.ReqFile); } catch { }
        try { File.Delete(P.TokenFile); } catch { }
        try { File.Delete(Path.Combine(P.Dir, "fail.stamp")); } catch { }

        var sb = new StringBuilder();
        sb.AppendLine("开始时间 " + DateTime.Now.ToString("HH:mm:ss.fff"));
        sb.AppendLine("锁屏前：" + P.Both());
        box.Text = sb.ToString();
        Application.DoEvents();

        bool ok = P.LockWorkStation();
        sb.AppendLine("LockWorkStation = " + ok);
        int waited = 0;
        while (waited < 3000 && !P.Locked()) { Thread.Sleep(150); waited += 150; }
        sb.AppendLine("锁屏生效用了 " + waited + "ms，" + P.Both());
        box.Text = sb.ToString();
        Application.DoEvents();

        if (delayMs > 1000)
        {
            sb.AppendLine("模拟手机慢一拍：先停 " + (delayMs / 1000) + " 秒（此时 LogonUI 已经以 0 块枚举过一遍）");
            int dw = 0;
            while (dw < delayMs)
            {
                Thread.Sleep(250); dw += 250;
                sb.AppendLine("  等待 " + dw + "ms：" + P.Both());
                box.Text = sb.ToString();
                Application.DoEvents();
            }
            if (!P.Locked())
            {
                sb.AppendLine("本次无效：这 4 秒里锁屏已经不在了，请重跑。");
                lastReport = sb.ToString();
                box.Text = lastReport;
                return;
            }
            sb.AppendLine("4 秒到，仍然锁着，现在投请求。");
        }

        try { File.Delete(P.TokenFile); } catch { }
        P.WriteReq();
        sb.AppendLine("已投放 auto.req（" + DateTime.Now.ToString("HH:mm:ss.fff") + "）");
        if (doNudge)
        {
            // 托盘同款：写完请求隔 350ms 让 SYSTEM 服务在 Winlogon 桌面按一下空格，
            // 把锁屏从"只有时钟"推进到"凭据页"，1.2 秒后还没开就再点一次。
            var th = new Thread(delegate()
            {
                try
                {
                    Thread.Sleep(350);
                    if (P.Locked())
                    {
                        P.FireNudge();
                        Thread.Sleep(1200);
                        if (P.Locked()) P.FireNudge();
                    }
                }
                catch { }
            });
            th.IsBackground = true;
            th.Start();
            sb.AppendLine("已请求「点一下」（350ms / 1.2s 各一次）");
        }

        bool unlocked = false;
        var t1 = DateTime.Now;
        int ms = 0;
        for (int i = 0; i < 50; i++)
        {
            Thread.Sleep(200);
            ms = (int)(DateTime.Now - t1).TotalMilliseconds;
            if (!P.Locked()) { unlocked = true; break; }
            box.Text = sb.ToString() + "等待中… " + ms + "ms";
            Application.DoEvents();
        }

        if (unlocked)
            sb.AppendLine(string.Format("结果：{0} ms 内自动解锁成功（全程无人按键）", ms));
        else
            sb.AppendLine("结果：8 秒内没有自动解锁 —— LogonUI 没替我们提交（需要人按键）");
        sb.AppendLine();
        sb.AppendLine("【cp.log 末尾 40 行】");
        sb.AppendLine(P.CpTail(40));
        lastReport = sb.ToString();
        box.Text = lastReport;
    }
}

static class Program
{
    [STAThread]
    static void Main()
    {
        Application.EnableVisualStyles();
        Application.SetCompatibleTextRenderingDefault(false);
        Application.Run(new LockTestForm());
    }
}
