package ua.co.tensa.modules.chat;

import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.DisconnectEvent;
import com.velocitypowered.api.event.player.PlayerChatEvent;

public final class ProxyChatListener {
    private final ProxyChatService service;
    private final ChatCommands commands;

    public ProxyChatListener(ProxyChatService service, ChatCommands commands) {
        this.service = service;
        this.commands = commands;
    }

    @Subscribe(priority = Short.MIN_VALUE)
    public void onPlayerChat(PlayerChatEvent event) {
        if (!event.getResult().isAllowed() || !service.shouldInterceptNative(event.getPlayer())) {
            return;
        }

        // Do not deny signed chat here: Velocity documents that cancellation can
        // disconnect modern clients. The backend TensaProxy bridge suppresses the
        // local ServerChatEvent after the proxy has fanned the message out.
        String message = event.getResult().getMessage().orElse(event.getMessage());
        if (ProxyChatText.isClientShare(message)) {
            return; // the backend bridge lets it through as ordinary signed chat
        }
        service.publishPlayer(event.getPlayer(), message, "global");
    }

    @Subscribe
    public void onDisconnect(DisconnectEvent event) {
        service.forget(event.getPlayer().getUniqueId());
        commands.forgetPlayer(event.getPlayer().getUniqueId());
    }
}
