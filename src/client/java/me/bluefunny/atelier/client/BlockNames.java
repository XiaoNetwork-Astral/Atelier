package me.bluefunny.atelier.client;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.locale.Language;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.world.level.block.Block;

public final class BlockNames {
    private BlockNames() {
    }

    public static Component display(Block block) {
        var name = block.getName();
        if (!(name.getContents() instanceof TranslatableContents text)
                || Language.getInstance().has(text.getKey())
                || !name.getString().equals(text.getKey())) {
            return name;
        }
        // Some mods translate only the matching item, even when their block item uses the block key.
        var id = BuiltInRegistries.BLOCK.getKey(block);
        return Component.translatableWithFallback(id.toLanguageKey("item"), id.toString());
    }
}
