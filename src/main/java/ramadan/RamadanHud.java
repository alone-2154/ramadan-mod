package ramadan;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

/** Panel on the right with the time left until iftar (single player or LAN host). */
public class RamadanHud implements ClientModInitializer {
    static volatile boolean visible = true;

    @Override
    public void onInitializeClient() {
        HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("ramadan", "panel"), (graphics, delta) -> {
            var lines = Ramadan.hud;
            if (!visible || lines.isEmpty()) return;
            var font = Minecraft.getInstance().font;
            int width = 150, x = graphics.guiWidth() - width - 6, y = 40;
            graphics.fill(x, y, x + width, y + lines.size() * 14 + 8, 0xB0101830);
            graphics.fill(x, y, x + width, y + 2, 0xFFD8A028);
            for (int i = 0; i < lines.size(); i++) {
                graphics.text(font, Component.literal(lines.get(i)), x + 8, y + 7 + i * 14,
                        i == 2 ? 0xFFFFD24A : 0xFFFFFFFF, true);
            }
        });
    }
}
