package com.savesync.probe;

import android.app.Activity;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.util.Log;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;

/**
 * M0 权限探针：以真实第三方 App 身份（非 adb shell 特权）验证
 * 1) scoped storage 下能否用 File API 读模拟器存档目录
 * 2) 私有目录 /Android/data/<pkg> 能否访问
 * 3) 是否持有 MANAGE_EXTERNAL_STORAGE
 * 结果同时写入 logcat（TAG=ProbeResult）与屏幕。
 */
public class MainActivity extends Activity {

    private static final String TAG = "ProbeResult";
    private final StringBuilder sb = new StringBuilder();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        TextView tv = new TextView(this);
        tv.setTextSize(12f);
        tv.setPadding(24, 24, 24, 24);
        ScrollView sv = new ScrollView(this);
        sv.addView(tv);
        setContentView(sv);

        header();
        probeRead("A_RA_saves", new File(root(), "RetroArch/saves"));
        probeRead("B_RA_cfg", new File(root(), "RetroArch/retroarch.cfg"));
        probeRead("C_ANDROIDDATA_dir", new File(root(), "Android/data/com.retroarch.aarch64"));
        probeRead("D_ANDROIDDATA_file",
                new File(root(), "Android/data/com.retroarch.aarch64/files/retroarch.cfg"));
        probeRead("E_roms", new File(root(), "roms"));
        probeRead("F_sdcard_root", root());
        probeWrite("G_RA_saves_write", new File(root(), "RetroArch/saves"));
        probeWrite("H_extfiles_write", getExternalFilesDir(null));
        probeWrite("I_androiddata_write",
                new File(root(), "Android/data/com.retroarch.aarch64/files"));

        String out = sb.toString();
        Log.i(TAG, out);
        tv.setText(out);
    }

    private File root() {
        return Environment.getExternalStorageDirectory();
    }

    private void header() {
        sb.append("=== M0 权限探针 ===\n");
        sb.append("pkg=").append(getPackageName()).append("\n");
        sb.append("targetSdk=").append(getApplicationInfo().targetSdkVersion)
          .append("  deviceSDK=").append(Build.VERSION.SDK_INT).append("\n");
        boolean mng = Build.VERSION.SDK_INT >= 30 && Environment.isExternalStorageManager();
        sb.append("MANAGE_EXTERNAL_STORAGE=").append(mng).append("\n");
        int rs = checkSelfPermission("android.permission.READ_EXTERNAL_STORAGE");
        sb.append("READ_EXTERNAL_STORAGE=").append(rs == 0 ? "granted" : "denied").append("\n");
        sb.append("sdcard=").append(root()).append("\n");
        sb.append("extFilesDir=").append(getExternalFilesDir(null)).append("\n\n");
    }

    private void probeRead(String label, File f) {
        boolean exists = f.exists();
        boolean canRead = f.canRead();
        String detail;
        try {
            if (f.isDirectory()) {
                String[] kids = f.list();
                if (kids == null) {
                    detail = "list=NULL(被拒)";
                } else {
                    detail = "list=" + kids.length + "项";
                    // 关键：能列目录不等于能读文件内容，逐个试读
                    int ok = 0, fail = 0;
                    String firstErr = "";
                    for (String k : kids) {
                        if (!k.endsWith(".srm") && !k.endsWith(".sav") && !k.endsWith(".bin")) continue;
                        try {
                            FileInputStream in = new FileInputStream(new File(f, k));
                            byte[] b = new byte[64];
                            int n = in.read(b);
                            in.close();
                            if (n > 0) ok++;
                        } catch (Throwable t) {
                            fail++;
                            if (firstErr.isEmpty()) firstErr = t.getClass().getSimpleName() + ":" + t.getMessage();
                        }
                    }
                    detail += " contentRead=ok" + ok + "/fail" + fail
                            + (fail > 0 ? " (" + firstErr + ")" : "");
                }
            } else {
                FileInputStream in = new FileInputStream(f);
                byte[] buf = new byte[16];
                int n = in.read(buf);
                in.close();
                detail = "read=" + n + "B ok";
            }
        } catch (Throwable t) {
            detail = "EX " + t.getClass().getSimpleName() + ": " + t.getMessage();
        }
        line(label, f, "exists=" + exists + " canRead=" + canRead, detail);
    }

    private void probeWrite(String label, File dir) {
        String detail;
        try {
            File t = new File(dir, "_probe_" + System.currentTimeMillis() + ".txt");
            FileOutputStream o = new FileOutputStream(t);
            o.write("x".getBytes());
            o.close();
            detail = "write=OK";
            //noinspection ResultOfMethodCallIgnored
            t.delete();
        } catch (Throwable e) {
            detail = "write=EX " + e.getClass().getSimpleName() + ": " + e.getMessage();
        }
        line(label, dir, "", detail);
    }

    private void line(String label, File f, String mid, String detail) {
        sb.append(label).append("  ").append(f.getAbsolutePath()).append("\n    ");
        if (!mid.isEmpty()) sb.append(mid).append("  ");
        sb.append(detail).append("\n");
    }
}
