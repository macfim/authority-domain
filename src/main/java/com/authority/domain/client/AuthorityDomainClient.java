package com.authority.domain.client;

import com.authority.domain.AuthorityDomain;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;

import net.minecraft.client.KeyMapping;
import net.minecraft.client.multiplayer.ClientPacketListener;

import org.lwjgl.glfw.GLFW;

/**
 * Client side: bind keys to "say the word" — pressing the Set/Clear Matrix key runs the matching
 * {@code /matrix} command on the server (single-player friendly). Set defaults to <b>K</b>; Clear is
 * unbound by default. Rebind both in Options → Controls.
 */
public final class AuthorityDomainClient implements ClientModInitializer {
	private KeyMapping setKey;
	private KeyMapping clearKey;
	private KeyMapping showKey;
	private KeyMapping readKey;

	@Override
	public void onInitializeClient() {
		setKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
				"key.authority_domain.set", GLFW.GLFW_KEY_K, KeyMapping.Category.GAMEPLAY));
		clearKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
				"key.authority_domain.clear", GLFW.GLFW_KEY_UNKNOWN, KeyMapping.Category.GAMEPLAY));
		showKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
				"key.authority_domain.show", GLFW.GLFW_KEY_UNKNOWN, KeyMapping.Category.GAMEPLAY));
		readKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
				"key.authority_domain.read", GLFW.GLFW_KEY_UNKNOWN, KeyMapping.Category.GAMEPLAY));

		ClientTickEvents.END_CLIENT_TICK.register(client -> {
			ClientPacketListener connection = client.getConnection();
			if (connection == null) {
				return;
			}
			while (setKey.consumeClick()) {
				connection.sendCommand("matrix set");
			}
			while (clearKey.consumeClick()) {
				connection.sendCommand("matrix clear");
			}
			while (showKey.consumeClick()) {
				connection.sendCommand("matrix show");
			}
			while (readKey.consumeClick()) {
				connection.sendCommand("matrix read");
			}
		});

		AuthorityDomain.LOGGER.info("[Authority: Domain] Client keybinds registered (Set Matrix = K by default).");
	}
}
