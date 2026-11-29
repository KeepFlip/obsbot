package pl.obsbot;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.util.math.BlockPos;

import java.nio.file.Files;
import java.nio.file.Path;

public class ObsBotConfig {
    public int[] pole1, pole2, chest, ender, portal;
    public boolean highlight = true;
    public int depositStacks = 9;
    public int homeWaitSec = 4;
    public int minHealth = 6;
    public boolean lavaStop = true;
    public boolean protectFrame = false;
    public boolean collect = true;
    public boolean autoDetect = true;
    public boolean repair = false;
    public int repairMin = 10;

    private static final Path FILE = FabricLoader.getInstance().getConfigDir().resolve("obsbot.json");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    public static ObsBotConfig load() {
        try {
            if (Files.exists(FILE)) {
                ObsBotConfig c = GSON.fromJson(Files.readString(FILE), ObsBotConfig.class);
                if (c != null) return c;
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
        return new ObsBotConfig();
    }

    public void save() {
        try {
            Files.writeString(FILE, GSON.toJson(this));
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    public static int[] arr(BlockPos p) { return new int[]{p.getX(), p.getY(), p.getZ()}; }
    private static BlockPos pos(int[] a) { return a == null || a.length < 3 ? null : new BlockPos(a[0], a[1], a[2]); }

    public BlockPos pole1Pos() { return pos(pole1); }
    public BlockPos pole2Pos() { return pos(pole2); }
    public BlockPos chestPos() { return pos(chest); }
    public BlockPos enderPos() { return pos(ender); }
    public BlockPos portalPos() { return pos(portal); }
}
