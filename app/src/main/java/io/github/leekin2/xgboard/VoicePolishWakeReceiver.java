package io.github.leekin2.xgboard;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * 升级安装或开机后自动向 Gboard 发送显式包可见性握手广播，
 * 避免覆盖安装后未手动打开 XGboard 应用导致 Gboard 访问 {@link VoicePolishProvider} 报 provider_invisible。
 */
public final class VoicePolishWakeReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) return;
        String action = intent.getAction();
        if (!Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)
                && !Intent.ACTION_BOOT_COMPLETED.equals(action)) {
            return;
        }
        try {
            context.sendBroadcast(
                    new Intent(VoicePolishHook.ACTION_VISIBILITY_PING).setPackage(XGboardModule.GBOARD));
        } catch (Throwable ignored) { }
    }
}
