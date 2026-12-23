package com.github.tvbox.osc.ui.activity;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.text.TextUtils;
import android.view.View;
import android.widget.ImageView;
import android.widget.TextView;

import com.github.tvbox.osc.R;
import com.github.tvbox.osc.base.BaseActivity;
import com.github.tvbox.osc.receiver.PushReceiver;
import com.github.tvbox.osc.server.ControlManager;
import com.github.tvbox.osc.ui.tv.QRCodeGen;
import com.github.tvbox.osc.util.HawkConfig;
import com.github.tvbox.osc.util.ToastUtil;
import com.orhanobut.hawk.Hawk;

import me.jessyan.autosize.utils.AutoSizeUtils;

public class PushActivity extends BaseActivity {
    private ImageView ivQRCode;
    private TextView tvAddress;
    private TextView tvPairingPin;
    private TextView btnTogglePairing;
    private String currentAddress = "";

    @Override
    protected int getLayoutResID() {
        return R.layout.activity_push;
    }

    @Override
    protected void init() {
        initView();
        initData();
    }

    private void initView() {
        ivQRCode = findViewById(R.id.ivQRCode);
        tvAddress = findViewById(R.id.tvAddress);
        tvPairingPin = findViewById(R.id.tvPairingPin);
        btnTogglePairing = findViewById(R.id.btnTogglePairing);
        refreshQRCode();
        updatePairingUi();
        findViewById(R.id.pushLocal).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    ClipboardManager manager = (ClipboardManager) PushActivity.this.getSystemService(Context.CLIPBOARD_SERVICE);
                    if (manager != null) {
                        if (manager.hasPrimaryClip() && manager.getPrimaryClip() != null && manager.getPrimaryClip().getItemCount() > 0) {
                            ClipData.Item addedText = manager.getPrimaryClip().getItemAt(0);
                            CharSequence text = addedText.coerceToText(PushActivity.this);
                            if (text != null && !TextUtils.isEmpty(text.toString().trim())) {
                                PushReceiver.send(PushActivity.this, text.toString().trim());
                                ToastUtil.info(PushActivity.this, "已推送剪贴板内容");
                                return;
                            }
                        }
                    }
                    ToastUtil.info(PushActivity.this, "剪贴板为空");
                } catch (Throwable th) {
                    ToastUtil.error(PushActivity.this, "读取剪贴板失败");
                }
            }
        });
        findViewById(R.id.btnCopyAddress).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (TextUtils.isEmpty(currentAddress)) {
                    ToastUtil.error(PushActivity.this, "推送服务未就绪");
                    return;
                }
                ClipboardManager manager = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (manager != null) {
                    manager.setPrimaryClip(ClipData.newPlainText("ponyo_push_url", currentAddress));
                    ToastUtil.info(PushActivity.this, "已复制访问地址");
                }
            }
        });
        findViewById(R.id.btnRestartServer).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                ControlManager.get().restartServer();
                refreshQRCode();
                updatePairingUi();
                ToastUtil.info(PushActivity.this, "推送服务已重启");
            }
        });
        btnTogglePairing.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                boolean enabled = !Hawk.get(HawkConfig.REMOTE_PAIRING_ENABLED, false);
                Hawk.put(HawkConfig.REMOTE_PAIRING_ENABLED, enabled);
                updatePairingUi();
                ToastUtil.info(PushActivity.this, enabled ? "已开启远控配对码保护" : "已关闭远控配对码保护");
            }
        });
    }

    private void refreshQRCode() {
        currentAddress = ControlManager.get().getAddress(false);
        tvAddress.setText(String.format("手机/电脑扫描上方二维码或者直接浏览器访问地址\n%s", currentAddress));
        ivQRCode.setImageBitmap(QRCodeGen.generateBitmap(currentAddress + "push.html", AutoSizeUtils.mm2px(this, 300), AutoSizeUtils.mm2px(this, 300), 4));
    }

    private void updatePairingUi() {
        boolean enabled = Hawk.get(HawkConfig.REMOTE_PAIRING_ENABLED, false);
        btnTogglePairing.setText(enabled ? "配对码：开" : "配对码：关");
        String pin = ControlManager.get().getPairingPin();
        if (enabled && !TextUtils.isEmpty(pin)) {
            tvPairingPin.setText("远控配对码：" + pin);
            tvPairingPin.setVisibility(View.VISIBLE);
        } else {
            tvPairingPin.setVisibility(View.GONE);
        }
    }

    private void initData() {

    }
}