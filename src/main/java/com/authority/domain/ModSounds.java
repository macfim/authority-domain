package com.authority.domain;

import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.sounds.SoundEvent;

/**
 * The mod's sound events. {@code authority_domain:rewind} is the loop-back sting: the bundled
 * sounds.json maps it to a vanilla whoosh so it works out of the box, and a resource pack can
 * override the event with any {@code rewind.ogg} (e.g. the Re:Zero return sting) — no rebuild.
 */
public final class ModSounds {
	public static final SoundEvent REWIND = register("rewind");

	private static SoundEvent register(String name) {
		Identifier id = Identifier.fromNamespaceAndPath(AuthorityDomain.MOD_ID, name);
		return Registry.register(BuiltInRegistries.SOUND_EVENT, id, SoundEvent.createVariableRangeEvent(id));
	}

	/** Touch the class so the static registrations run during mod init (before registries freeze). */
	public static void init() {
	}

	private ModSounds() {
	}
}
