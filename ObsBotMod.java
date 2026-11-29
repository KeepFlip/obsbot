package pl.obsbot;

import com.mojang.brigadier.context.CommandContext;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.block.ChestBlock;
import net.minecraft.block.EnderChestBlock;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import org.lwjgl.glfw.GLFW;

public class ObsBotMod implements ClientModInitializer {
    public static ObsBotConfig cfg;
    public static Bot bot;
    private static KeyBinding openKey, stopKey;

    @Override
    public void onInitializeClient() {
        cfg = ObsBotConfig.load();
        bot = new Bot(cfg);

        openKey = KeyBindingHelper.registerKeyBinding(new KeyBinding("key.obsbot.open", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_F8, "category.obsbot"));
        stopKey = KeyBindingHelper.registerKeyBinding(new KeyBinding("key.obsbot.stop", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_J, "category.obsbot"));

        ClientTickEvents.END_CLIENT_TICK.register(mc -> {
            while (openKey.wasPressed()) {
                if (mc.currentScreen == null) mc.setScreen(new ObsBotScreen());
            }
            while (stopKey.wasPressed()) {
                if (bot.isActive()) bot.stop("Awaryjny stop (J)");
            }
            bot.tick();
        });

        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> {
            dispatcher.register(ClientCommandManager.literal("pole-1").executes(c -> setPole(c, 1)));
            dispatcher.register(ClientCommandManager.literal("pole-2").executes(c -> setPole(c, 2)));
            dispatcher.register(ClientCommandManager.literal("skrzynka-na-obs").executes(c -> setChest(c, false)));
            dispatcher.register(ClientCommandManager.literal("enderchest").executes(c -> setChest(c, true)));
        });

        Highlight.register();
    }

    /** Blok na który patrzy gracz, a jak żaden - blok na którym stoi. */
    private static BlockPos looked(MinecraftClient mc) {
        if (mc.crosshairTarget instanceof BlockHitResult h && h.getType() == HitResult.Type.BLOCK) return h.getBlockPos();
        return mc.player.getBlockPos();
    }

    private static int setPole(CommandContext<FabricClientCommandSource> c, int n) {
        MinecraftClient mc = MinecraftClient.getInstance();
        BlockPos p = looked(mc);
        if (n == 1) cfg.pole1 = ObsBotConfig.arr(p); else cfg.pole2 = ObsBotConfig.arr(p);
        cfg.save();
        c.getSource().sendFeedback(Text.literal("[ObsBot] Pole-" + n + " = " + p.toShortString()).formatted(Formatting.GREEN));
        return 1;
    }

    private static int setChest(CommandContext<FabricClientCommandSource> c, boolean ender) {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (!(mc.crosshairTarget instanceof BlockHitResult h) || h.getType() != HitResult.Type.BLOCK) {
            c.getSource().sendError(Text.literal("[ObsBot] Spójrz na " + (ender ? "enderchest" : "skrzynkę")));
            return 0;
        }
        BlockPos p = h.getBlockPos();
        Block b = mc.world.getBlockState(p).getBlock();
        if (ender && !(b instanceof EnderChestBlock)) {
            c.getSource().sendError(Text.literal("[ObsBot] To nie jest enderchest"));
            return 0;
        }
        if (!ender && !(b instanceof ChestBlock) && b != Blocks.BARREL) {
            c.getSource().sendError(Text.literal("[ObsBot] To nie jest skrzynka"));
            return 0;
        }
        if (ender) cfg.ender = ObsBotConfig.arr(p); else cfg.chest = ObsBotConfig.arr(p);
        cfg.save();
        c.getSource().sendFeedback(Text.literal("[ObsBot] " + (ender ? "Enderchest" : "Skrzynka na obsydian") + " ustawiona: " + p.toShortString()).formatted(Formatting.GREEN));
        return 1;
    }
}
