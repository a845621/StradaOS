package com.stradaos.launcher;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.view.KeyEvent;

/**
 * 媒体键接收器（车机 Android 4.4 必须用「清单里注册的广播组件」才能抢 MEDIA_BUTTON，
 * 4.4 的 AudioManager.registerMediaButtonEventReceiver 只认 ComponentName）。
 *
 * 首页播放器卡片上的 / 方向盘上的播放暂停、上一首、下一首会走 Main.mediaClick →
 * AudioManager.dispatchMediaKeyEvent，这里收到后转给内置的「本地音乐」播放器
 * （LocalMusicActivity 的静态状态），所以卡片上的按钮也能直接控制歌。
 */
public class MediaBtn extends BroadcastReceiver {

    @Override
    public void onReceive(Context c, Intent i) {
        try {
            if (i == null || !Intent.ACTION_MEDIA_BUTTON.equals(i.getAction())) return;
            KeyEvent k = (KeyEvent) i.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
            if (k == null || k.getAction() != KeyEvent.ACTION_DOWN) return;
            switch (k.getKeyCode()) {
                case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
                case KeyEvent.KEYCODE_MEDIA_PLAY:
                case KeyEvent.KEYCODE_MEDIA_PAUSE:
                case KeyEvent.KEYCODE_HEADSETHOOK:
                    LocalMusicActivity.cmdPlayPause();
                    break;
                case KeyEvent.KEYCODE_MEDIA_NEXT:
                    LocalMusicActivity.cmdStep(1);
                    break;
                case KeyEvent.KEYCODE_MEDIA_PREVIOUS:
                    LocalMusicActivity.cmdStep(-1);
                    break;
                default:
                    break;
            }
        } catch (Throwable t) {
            t.printStackTrace();
        }
    }
}
