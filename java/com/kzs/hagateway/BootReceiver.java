package com.kzs.hagateway;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** 开机自启: 仅在已选择"多模网关模式"时恢复 BLE 扫描服务; 不触碰 WiFi。 */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())
                && Prefs.isGateway(context)) {
            Intent i = new Intent(context, GatewayService.class);
            i.setAction(GatewayService.ACTION_START);
            context.startService(i);
        }
    }
}
