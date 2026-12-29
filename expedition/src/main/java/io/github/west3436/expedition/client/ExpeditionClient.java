package io.github.west3436.expedition.client;

import io.github.west3436.expedition.ExpeditionMod;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.client.gui.ConfigurationScreen;
import net.neoforged.neoforge.client.gui.IConfigScreenFactory;

/**
 * The client-only entry point. FML constructs it on the physical client only, so a dedicated server
 * never loads it.
 */
@Mod(value = ExpeditionMod.MOD_ID, dist = Dist.CLIENT)
public final class ExpeditionClient {
    public ExpeditionClient(ModContainer container) {
        // The Mods screen's Config button opens NeoForge's own screen over the server config, whose
        // names and tooltips are the language file's expedition.configuration entries.
        container.registerExtensionPoint(IConfigScreenFactory.class, ConfigurationScreen::new);
    }
}
