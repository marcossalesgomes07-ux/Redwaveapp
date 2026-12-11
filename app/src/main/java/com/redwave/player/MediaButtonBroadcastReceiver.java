package com.redwave.player;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.support.v4.media.session.MediaSessionCompat;
import androidx.media.session.MediaButtonReceiver;

/**
 * Rede de seguranca: se o Android nao entregar o botao do fone direto na sessao
 * (por exemplo, com a musica pausada), ele chega aqui e e repassado a sessao.
 */
public class MediaButtonBroadcastReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (!Intent.ACTION_MEDIA_BUTTON.equals(intent.getAction())) return;
        MediaSessionCompat s = AudioKeepAliveService.session;
        if (s != null) {
            MediaButtonReceiver.handleIntent(s, intent);
        }
    }
}
