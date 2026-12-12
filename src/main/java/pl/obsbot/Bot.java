package pl.obsbot;

import net.minecraft.block.Blocks;
import net.minecraft.block.BlockState;
import net.minecraft.block.ChestBlock;
import net.minecraft.block.EnderChestBlock;
import net.minecraft.block.NetherPortalBlock;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.DeathScreen;
import net.minecraft.client.gui.screen.GameMenuScreen;
import net.minecraft.client.gui.screen.ingame.GenericContainerScreen;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.entity.ItemEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.tag.FluidTags;
import net.minecraft.screen.GenericContainerScreenHandler;
import net.minecraft.screen.slot.Slot;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.RaycastContext;
import net.minecraft.world.World;
import net.minecraft.world.chunk.ChunkStatus;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Cykl: /home (Domek #1) -> [enderchest: kilof] -> [skrzynka: obsydian] -> portal -> nether -> kopanie -> zbieranie -> /home -> ...
 * Błędy nie wyłączają bota: robi ponowienie cyklu (max 8 błędów pod rząd). Zatrzymuje się tylko przy twardych problemach
 * (brak kilofa, pełna skrzynka, rozłączenie, ręczny stop).
 */
public class Bot {
    public enum Stage {
        OFF("Wyłączony"), HOME_SEND("Wysyłam /home"), HOME_MENU("Menu /home"), HOME_WAIT("Czekam po /home"),
        HOME_DECIDE("Sprawdzam stan"), WALK_ENDER("Idę do enderchesta"), ENDER("Enderchest"),
        WALK_CHEST("Idę do skrzynki"), CHEST("Odkładam obsydian"), TO_PORTAL("Idę do portalu"),
        PORTAL_WAIT("Czekam w portalu"), NETHER_WAIT("Nether - ładowanie"), LEAVE_PORTAL("Wychodzę z portalu"),
        COLLECT("Zbieram obsydian z podłogi"), MINE("Kopię obsydian"), RECOVER("Ponawiam po błędzie");

        public final String label;
        Stage(String l) { label = l; }
    }

    private static final Pattern HOME_NAME = Pattern.compile("Domek #1(?!\\d)");
    private static final double REACH = 4.4;
    private static final int MAX_FAILS = 8;
    private static final int MARGIN = 0; // kopie WYŁĄCZNIE wewnątrz pola z /pole-1 i /pole-2 (bez marginesu)
    private static final Direction[] H = {Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST};

    private final ObsBotConfig cfg;
    private final MinecraftClient mc = MinecraftClient.getInstance();

    public Stage stage = Stage.OFF;
    public String msg = "";
    public boolean msgError;
    public int mined, cycles;
    public BlockPos target;

    private int ticks, sub, retries, mineTicks, walkTicks, lastClick, scanWait;
    private int failCount, nullTicks, deadTicks;
    private boolean enderTried, chestTried, walking, deadFlag;
    private final Set<BlockPos> skip = new HashSet<>();
    private final Set<Integer> tried = new HashSet<>();
    private final Set<Integer> ignoredItems = new HashSet<>();
    private int repairTicks, repairWait, collectId = -1, collectTicks;
    private boolean lowRepairTried;
    private int leaveDx, leaveDz;
    private int scanTotal, scanSkipped, scanFrame, skipRetries;
    private List<BlockPos> path;
    private int pathIdx;
    private BlockPos pathFor;
    private double lastWalkDist = Double.MAX_VALUE;

    public Bot(ObsBotConfig cfg) { this.cfg = cfg; }

    public boolean isActive() { return stage != Stage.OFF; }

    public void resetStats() { mined = 0; cycles = 0; }

    // ---------- start / stop ----------

    public void start() {
        ClientPlayerEntity p = mc.player;
        if (p == null || mc.world == null) return;
        if (!goodPick(p.getInventory().getStack(0))) {
            warn("Włóż diamentowy lub netherytowy kilof do slotu 1!");
            return;
        }
        if (!pickOk(p.getInventory().getStack(0))) {
            warn("Kilof w slocie 1 ma <= 50 użyć!");
            return;
        }
        if ((cfg.pole1Pos() == null || cfg.pole2Pos() == null) && !cfg.autoDetect) {
            warn("Ustaw pole komendami /pole-1 i /pole-2 (albo włącz auto-wykrywanie)");
            return;
        }
        p.getInventory().selectedSlot = 0;
        retries = 0;
        failCount = 0;
        nullTicks = 0;
        deadFlag = false;
        enderTried = chestTried = false;
        repairTicks = 0;
        repairWait = 0;
        lowRepairTried = false;
        ignoredItems.clear();
        target = null;
        skip.clear();
        skipRetries = 0;
        info("Start");
        if (inNether()) { scanWait = 0; go(Stage.MINE); } else go(Stage.HOME_SEND);
    }

    public void stop(String why) {
        stage = Stage.OFF;
        target = null;
        release();
        warn(why);
        if (mc.player != null) {
            mc.player.sendMessage(Text.literal("[ObsBot] " + why).formatted(Formatting.RED), false);
        }
    }

    public void info(String s) { msg = s; msgError = false; }
    public void warn(String s) { msg = s; msgError = true; }

    /** Błąd niekrytyczny: nie wyłączaj bota, odczekaj chwilę i zacznij cykl od /home. */
    private void fail(String why) {
        release();
        target = null;
        retries = 0;
        if (mc.player != null && mc.currentScreen instanceof GenericContainerScreen) mc.player.closeHandledScreen();
        if (++failCount > MAX_FAILS) { stop("Za dużo błędów pod rząd: " + why); return; }
        warn(why + " - ponawiam (" + failCount + "/" + MAX_FAILS + ")");
        if (mc.player != null) mc.player.sendMessage(Text.literal("[ObsBot] " + why).formatted(Formatting.YELLOW), false);
        go(Stage.RECOVER);
    }

    // ---------- main tick ----------

    public void tick() {
        if (stage == Stage.OFF) return;
        ClientPlayerEntity p = mc.player;
        if (p == null || mc.world == null || mc.interactionManager == null) {
            release();
            if (++nullTicks > 20 * 30) stop("Rozłączono ze światem");
            return;
        }
        nullTicks = 0;
        if (mc.currentScreen instanceof ObsBotScreen) { release(); return; }

        // śmierć: odrodź się i zacznij od /home
        if (mc.currentScreen instanceof DeathScreen || !p.isAlive()) {
            deadFlag = true;
            release();
            if (deadTicks++ % 40 == 0) p.requestRespawn();
            return;
        }
        if (deadFlag) {
            deadFlag = false;
            deadTicks = 0;
            info("Odrodzono się - wracam /home");
            go(Stage.RECOVER);
            return;
        }
        // menu pauzy po utracie fokusu okna nie może zatrzymać bota
        if (mc.currentScreen instanceof GameMenuScreen && !mc.isWindowFocused()) mc.setScreen(null);

        // niskie HP: wracaj do domu / czekaj na regenerację zamiast się wyłączać
        if (p.getHealth() + p.getAbsorptionAmount() <= cfg.minHealth) {
            boolean homeStage = stage == Stage.HOME_SEND || stage == Stage.HOME_MENU || stage == Stage.HOME_WAIT
                    || stage == Stage.HOME_DECIDE || stage == Stage.RECOVER;
            if (!homeStage) {
                if (inNether()) { goHome("Niskie HP - wracam /home"); return; }
                info("Niskie HP - czekam na regenerację");
                release();
                return;
            }
        }

        ticks++;
        repairTicks++;
        walking = false;

        // /repair co ustawiony czas - w KAŻDYM etapie (dopóki nie jest otwarte żadne menu)
        if (cfg.repair && repairTicks >= cfg.repairMin * 1200 && mc.currentScreen == null) {
            if (p.getInventory().selectedSlot != 0) p.getInventory().selectedSlot = 0; // najpierw zsynchronizuj slot z serwerem
            else sendRepair(p);
        }

        switch (stage) {
            case RECOVER -> recover(p);
            case HOME_SEND -> homeSend(p);
            case HOME_MENU -> homeMenu(p);
            case HOME_WAIT -> homeWait(p);
            case HOME_DECIDE -> homeDecide(p);
            case WALK_ENDER -> walkToBlock(cfg.enderPos(), Stage.ENDER);
            case WALK_CHEST -> walkToBlock(cfg.chestPos(), Stage.CHEST);
            case ENDER -> enderStage(p);
            case CHEST -> chestStage(p);
            case TO_PORTAL -> toPortal(p);
            case PORTAL_WAIT -> portalWait(p);
            case NETHER_WAIT -> netherWait(p);
            case LEAVE_PORTAL -> leavePortal(p);
            case COLLECT -> collect(p);
            case MINE -> mine(p);
            default -> { }
        }
        if (!walking) release();
    }

    private void go(Stage s) { stage = s; ticks = 0; sub = 0; }

    private void goHome(String why) {
        info(why);
        lowRepairTried = false;
        enderTried = false;
        chestTried = false;
        target = null;
        go(Stage.HOME_SEND);
    }

    private void recover(ClientPlayerEntity p) {
        if (mc.currentScreen != null && !(mc.currentScreen instanceof DeathScreen)) p.closeHandledScreen();
        if (ticks >= 100) goHome("Ponawiam cykl od /home");
    }

    // ---------- /home ----------

    private void homeSend(ClientPlayerEntity p) {
        if (ticks == 1 && mc.currentScreen != null) p.closeHandledScreen();
        if (ticks >= 4) {
            p.networkHandler.sendChatCommand("home");
            go(Stage.HOME_MENU);
        }
    }

    private void homeMenu(ClientPlayerEntity p) {
        if (mc.currentScreen instanceof GenericContainerScreen gcs) {
            if (++sub < 6) return; // poczekaj aż itemy się załadują
            GenericContainerScreenHandler h = gcs.getScreenHandler();
            int size = h.getRows() * 9;
            for (Slot s : h.slots) {
                if (s.id >= size) break;
                ItemStack st = s.getStack();
                if (st.isEmpty()) continue;
                if (HOME_NAME.matcher(st.getName().getString()).find()) {
                    mc.interactionManager.clickSlot(h.syncId, s.id, 0, SlotActionType.PICKUP, p); // LPM = teleport
                    retries = 0;
                    info("Teleport do Domek #1");
                    go(Stage.HOME_WAIT);
                    return;
                }
            }
            if (sub > 40) fail("Nie znaleziono 'Domek #1' w menu /home");
        } else if (ticks > 80) {
            if (++retries > 3) fail("Menu /home się nie otwiera");
            else go(Stage.HOME_SEND);
        }
    }

    private void homeWait(ClientPlayerEntity p) {
        if (ticks >= Math.max(1, cfg.homeWaitSec) * 20) {
            if (mc.currentScreen != null) p.closeHandledScreen();
            go(Stage.HOME_DECIDE);
        }
    }

    private void homeDecide(ClientPlayerEntity p) {
        if (repairWait > 0) { repairWait--; return; }
        if (inNether()) { // teleport nie zadziałał
            if (++retries > 3) fail("/home nie przeniósł z Nethera");
            else go(Stage.HOME_SEND);
            return;
        }
        retries = 0;
        if (!pickOk(p.getInventory().getStack(0))) {
            if (cfg.repair && !lowRepairTried) { lowRepairTried = true; sendRepair(p); repairWait = 30; return; }
            if (cfg.enderPos() == null) { stop("Kilof <= 50 użyć - ustaw enderchest (/enderchest)"); return; }
            if (enderTried) { stop("Brak kilofa z >50 użyciami (enderchest)"); return; }
            enderTried = true;
            go(Stage.WALK_ENDER);
            return;
        }
        if (needDeposit(p) && !chestTried) {
            if (cfg.chestPos() == null) { stop("Ustaw skrzynkę komendą /skrzynka-na-obs"); return; }
            chestTried = true;
            go(Stage.WALK_CHEST);
            return;
        }
        go(Stage.TO_PORTAL);
    }

    // ---------- skrzynki ----------

    private void walkToBlock(BlockPos pos, Stage next) {
        ClientPlayerEntity p = mc.player;
        if (pos == null) { stop("Nie ustawiono skrzyni"); return; }
        Vec3d c = Vec3d.ofCenter(pos);
        if (p.getEyePos().distanceTo(c) <= 3.8) { tried.clear(); go(next); lastClick = 0; return; }
        if (ticks > 400) { fail("Nie mogę dojść do skrzyni"); return; }
        if (!walkTo(c)) fail("Lawa/dziura przed botem");
    }

    /**
     * true gdy kontener jest otwarty i zsynchronizowany.
     * Próby klikania naprzemiennie (co 1 s): raz jak prawdziwy gracz (celowanie + kliknięcie w ścianę bloku),
     * raz wariant dawny (kliknięcie w środek bloku w tym samym ticku co obrót) - działa jedno albo drugie, zależnie od serwera.
     */
    private boolean containerReady(BlockPos pos) {
        ClientPlayerEntity p = mc.player;
        if (!(mc.currentScreen instanceof GenericContainerScreen)) {
            BlockState st = mc.world.getBlockState(pos);
            if (ticks == 1 && !(st.getBlock() instanceof ChestBlock) && !(st.getBlock() instanceof EnderChestBlock) && !st.isOf(Blocks.BARREL)) {
                fail("W zapisanym miejscu " + pos.toShortString() + " nie ma skrzynki (jest: " + st.getBlock().getTranslationKey() + "). Ustaw ją ponownie komendą");
                return false;
            }
            BlockHitResult face = rayTo(p, pos);
            Vec3d aim = face != null ? face.getPos() : Vec3d.ofCenter(pos);
            lookAt(aim);
            if (ticks % 20 == 4) {
                int attempt = ticks / 20;
                BlockHitResult use = (attempt % 2 == 0 && face != null)
                        ? face
                        : new BlockHitResult(Vec3d.ofCenter(pos), Direction.UP, pos, false);
                mc.interactionManager.interactBlock(p, Hand.MAIN_HAND, use);
                p.swingHand(Hand.MAIN_HAND);
            }
            if (ticks > 200) {
                double dist = p.getEyePos().distanceTo(Vec3d.ofCenter(pos));
                fail(String.format(java.util.Locale.ROOT, "Nie mogę otworzyć skrzyni %s (dystans %.1f, nad nią: %s, ściana widoczna: %s)",
                        pos.toShortString(), dist, mc.world.getBlockState(pos.up()).getBlock().getTranslationKey(), face != null ? "tak" : "nie"));
            }
            return false;
        }
        return ++sub > 8;
    }

    private void enderStage(ClientPlayerEntity p) {
        BlockPos pos = cfg.enderPos();
        if (pos == null) { stop("Nie ustawiono enderchesta"); return; }
        if (!containerReady(pos)) return;
        GenericContainerScreenHandler h = ((GenericContainerScreen) mc.currentScreen).getScreenHandler();
        if (sub == 9) {
            int chestSize = h.getRows() * 9;
            int hotbar0 = h.slots.size() - 9; // slot 1 paska
            int repl = -1;
            for (int i = 0; i < chestSize; i++) {
                if (pickOk(h.slots.get(i).getStack())) { repl = i; break; }
            }
            if (repl >= 0) {
                // SWAP z hotbarem 0: stary kilof ląduje w tym slocie enderchesta, nowy w slocie 1
                mc.interactionManager.clickSlot(h.syncId, repl, 0, SlotActionType.SWAP, p);
                info("Wymieniono kilof z enderchesta");
            } else if (!h.slots.get(hotbar0).getStack().isEmpty()) {
                // shift-klik = pierwszy wolny slot enderchesta
                mc.interactionManager.clickSlot(h.syncId, hotbar0, 0, SlotActionType.QUICK_MOVE, p);
                info("Kilof odłożony do enderchesta");
            }
        } else if (sub > 20) {
            p.closeHandledScreen();
            go(Stage.HOME_DECIDE);
        }
    }

    private void chestStage(ClientPlayerEntity p) {
        BlockPos pos = cfg.chestPos();
        if (pos == null) { stop("Nie ustawiono skrzynki"); return; }
        if (!containerReady(pos)) return;
        GenericContainerScreenHandler h = ((GenericContainerScreen) mc.currentScreen).getScreenHandler();
        int chestSize = h.getRows() * 9;
        Slot next = null;
        for (Slot s : h.slots) {
            if (s.id < chestSize) continue;
            if (s.getStack().isOf(Items.OBSIDIAN) && !tried.contains(s.id)) { next = s; break; }
        }
        if (next != null) {
            if (sub % 2 == 1) {
                mc.interactionManager.clickSlot(h.syncId, next.id, 0, SlotActionType.QUICK_MOVE, p);
                tried.add(next.id);
                lastClick = sub;
            }
        } else if (sub - lastClick > 8) {
            p.closeHandledScreen();
            if (needDeposit(p)) stop("Skrzynka na obsydian jest pełna");
            else go(Stage.HOME_DECIDE);
        }
    }

    // ---------- portal ----------

    private void toPortal(ClientPlayerEntity p) {
        if (inNether()) { go(Stage.NETHER_WAIT); return; }
        BlockPos portal = cfg.portalPos();
        if (portal == null || !mc.world.getBlockState(portal).isOf(Blocks.NETHER_PORTAL)) {
            portal = detectPortal();
            if (portal == null) { fail("Nie wykryto portalu w pobliżu domku"); return; }
        }
        if (inPortal(p)) { go(Stage.PORTAL_WAIT); return; }
        if (ticks > 600) { fail("Nie mogę dojść do portalu"); return; }
        if (!walkTo(Vec3d.ofBottomCenter(portal))) fail("Lawa/dziura przed botem");
    }

    private void portalWait(ClientPlayerEntity p) {
        if (inNether()) { go(Stage.NETHER_WAIT); return; }
        if (!inPortal(p)) { go(Stage.TO_PORTAL); return; }
        if (ticks > 400) fail("Portal nie przeniósł do Nethera");
    }

    /** Po przejściu portalem: poczekaj aż załadują się chunki i zacznij szukać obsydianu. */
    private void netherWait(ClientPlayerEntity p) {
        if (!inNether()) { go(Stage.TO_PORTAL); return; }
        boolean loaded = chunkLoaded(p.getBlockPos().getX() >> 4, p.getBlockPos().getZ() >> 4);
        if ((ticks >= 40 && loaded) || ticks > 300) {
            cycles++;
            failCount = 0;
            skip.clear();
            skipRetries = 0;
            target = null;
            scanWait = 0;
            mineTicks = walkTicks = 0;
            if (cfg.protectFrame) { info("W Netherze - wychodzę z portalu"); go(Stage.LEAVE_PORTAL); }
            else { info("W Netherze - szukam obsydianu"); go(Stage.MINE); }
        }
    }

    /** Po teleporcie stoimy w portalu: wyjdź z niego PROSTOPADLE do płaszczyzny portalu, w stronę pola. */
    private void leavePortal(ClientPlayerEntity p) {
        if (!inNether()) { go(Stage.TO_PORTAL); return; }
        if (ticks == 1) {
            BlockPos b = p.getBlockPos();
            BlockState st = mc.world.getBlockState(b);
            if (!st.isOf(Blocks.NETHER_PORTAL)) st = mc.world.getBlockState(b.up());
            if (!st.isOf(Blocks.NETHER_PORTAL)) { info("Szukam obsydianu"); go(Stage.MINE); return; }
            Direction.Axis axis = st.get(NetherPortalBlock.AXIS);
            Vec3d goal = fieldCenter(p);
            if (axis == Direction.Axis.X) { leaveDx = 0; leaveDz = goal.z >= p.getZ() ? 1 : -1; }
            else { leaveDz = 0; leaveDx = goal.x >= p.getX() ? 1 : -1; }
        }
        if (ticks > 5 && !nearPortal(p, 2)) { info("Szukam obsydianu"); go(Stage.MINE); return; }
        if (ticks > 120) { go(Stage.MINE); return; }
        if (ticks == 50) { leaveDx = -leaveDx; leaveDz = -leaveDz; } // zablokowane z jednej strony - spróbuj z drugiej
        walkTo(new Vec3d(p.getX() + leaveDx * 5, p.getY(), p.getZ() + leaveDz * 5), false);
    }

    private boolean nearPortal(ClientPlayerEntity p, int r) {
        BlockPos c = p.getBlockPos();
        BlockPos.Mutable m = new BlockPos.Mutable();
        for (int dx = -r; dx <= r; dx++)
            for (int dz = -r; dz <= r; dz++)
                for (int dy = -1; dy <= 2; dy++) {
                    m.set(c.getX() + dx, c.getY() + dy, c.getZ() + dz);
                    if (mc.world.getBlockState(m).isOf(Blocks.NETHER_PORTAL)) return true;
                }
        return false;
    }

    private Vec3d fieldCenter(ClientPlayerEntity p) {
        BlockPos a = cfg.pole1Pos(), b = cfg.pole2Pos();
        if (a == null || b == null) return p.getPos().add(1, 0, 0);
        return new Vec3d((a.getX() + b.getX()) / 2.0 + 0.5, p.getY(), (a.getZ() + b.getZ()) / 2.0 + 0.5);
    }

    /** Szuka najbliższego bloku portalu wokół gracza i zapisuje go. */
    public BlockPos detectPortal() {
        ClientPlayerEntity p = mc.player;
        if (p == null || mc.world == null) return null;
        BlockPos c = p.getBlockPos();
        BlockPos best = null;
        double bd = Double.MAX_VALUE;
        BlockPos.Mutable m = new BlockPos.Mutable();
        for (int dx = -24; dx <= 24; dx++)
            for (int dy = -10; dy <= 10; dy++)
                for (int dz = -24; dz <= 24; dz++) {
                    m.set(c.getX() + dx, c.getY() + dy, c.getZ() + dz);
                    if (!mc.world.getBlockState(m).isOf(Blocks.NETHER_PORTAL)) continue;
                    double d = m.getSquaredDistance(c);
                    if (d < bd) { bd = d; best = m.toImmutable(); }
                }
        if (best != null) {
            cfg.portal = ObsBotConfig.arr(best);
            cfg.save();
        }
        return best;
    }

    // ---------- kopanie ----------

    private void mine(ClientPlayerEntity p) {
        if (!inNether()) {
            if (ticks > 200) goHome("Nie jestem w Netherze - wracam");
            return;
        }
        if (repairWait > 0) { repairWait--; return; }
        p.getInventory().selectedSlot = 0;
        if (pickOk(p.getInventory().getStack(0))) {
            lowRepairTried = false;
        } else {
            if (cfg.repair && !lowRepairTried) { lowRepairTried = true; sendRepair(p); repairWait = 30; return; }
            finishTrip("Kilof <= 50 użyć - odkładam");
            return;
        }
        if (needDeposit(p)) { finishTrip("Ekwipunek pełny - odkładam obsydian"); return; }
        if (emptySlots(p) == 0) { stop("Pełny ekwipunek (bez obsydianu)"); return; }

        if (target != null && !mc.world.getBlockState(target).isOf(Blocks.OBSIDIAN)) {
            mined++;
            failCount = 0;
            target = null;
            scanWait = 0;
        }
        if (target == null) {
            if (scanWait > 0) { scanWait--; approachField(p); return; }
            target = pickTarget(p);
            mineTicks = walkTicks = 0;
            lastWalkDist = Double.MAX_VALUE;
            path = null;
            if (stage == Stage.OFF) return;
            if (target == null) {
                scanWait = 10;
                if (ticks < 60) return;                              // chwila na załadowanie świata po portalu
                if (!fieldLoaded() && ticks < 20 * 60) { approachField(p); return; } // pole jeszcze niezaładowane - idź w jego stronę
                if (!skip.isEmpty() && skipRetries < 2) { skipRetries++; skip.clear(); scanWait = 0; return; } // druga próba pominiętych
                finishTrip("Brak obsydianu w polu (" + scanInfo() + ") - wracam /home");
                return;
            }
            info("Cel: obsydian " + target.toShortString());
        }

        BlockHitResult hit = rayTo(p, target);
        if (hit != null && p.getEyePos().distanceTo(hit.getPos()) <= REACH) {
            if (!safeBreak(p, target)) { skip.add(target); target = null; return; }
            lookAt(hit.getPos());
            mc.interactionManager.updateBlockBreakingProgress(target, hit.getSide());
            p.swingHand(Hand.MAIN_HAND);
            if (++mineTicks > 20 * 45) { skip.add(target); target = null; }
        } else {
            // brak bezpośredniego dostępu: znajdź miejsce, z którego da się trafić w blok, i dojdź tam ścieżką
            if (++walkTicks > 20 * 25) { skip.add(target); target = null; path = null; info("Za długo idę do bloku - pomijam"); return; }
            if (path == null || !target.equals(pathFor)) {
                path = findPath(p, target);
                pathFor = target;
                pathIdx = 0;
                if (path == null) { skip.add(target); target = null; info("Brak dojścia do bloku - pomijam"); return; }
            }
            if (followPath(p)) path = null; // doszliśmy - w następnym ticku powinien być już widok na blok
        }
    }

    // ---------- prosta nawigacja (BFS po blokach) ----------

    private boolean passable(BlockPos pos) {
        BlockState s = mc.world.getBlockState(pos);
        if (s.isOf(Blocks.FIRE) || s.isOf(Blocks.SOUL_FIRE)) return false;
        return s.getCollisionShape(mc.world, pos).isEmpty() && s.getFluidState().isEmpty();
    }

    /** Czy gracz może stać z nogami w tym bloku (2 wolne bloki, solidna podłoga, bez lawy obok). */
    private boolean walkable(BlockPos feet) {
        if (!passable(feet) || !passable(feet.up())) return false;
        BlockPos below = feet.down();
        BlockState bs = mc.world.getBlockState(below);
        if (bs.getCollisionShape(mc.world, below).isEmpty() || bs.isOf(Blocks.MAGMA_BLOCK)) return false;
        for (Direction d : H) {
            if (mc.world.getBlockState(feet.offset(d)).getFluidState().isIn(FluidTags.LAVA)) return false;
        }
        return true;
    }

    private boolean goodSpot(ClientPlayerEntity p, BlockPos feet, BlockPos target) {
        Vec3d eye = new Vec3d(feet.getX() + 0.5, feet.getY() + 1.62, feet.getZ() + 0.5);
        Vec3d tc = Vec3d.ofCenter(target);
        if (eye.squaredDistanceTo(tc) > 4.0 * 4.0) return false;
        BlockHitResult r = mc.world.raycast(new RaycastContext(eye, tc,
                RaycastContext.ShapeType.COLLIDER, RaycastContext.FluidHandling.NONE, p));
        return r.getType() == HitResult.Type.BLOCK && r.getBlockPos().equals(target);
    }

    /** Najkrótsza ścieżka (w krokach) do miejsca, z którego widać i można kopnąć blok. null = brak dojścia. */
    private List<BlockPos> findPath(ClientPlayerEntity p, BlockPos target) {
        BlockPos start = p.getBlockPos();
        ArrayDeque<BlockPos> q = new ArrayDeque<>();
        HashMap<BlockPos, BlockPos> parent = new HashMap<>();
        q.add(start);
        parent.put(start, start);
        int nodes = 0;
        while (!q.isEmpty() && nodes++ < 3000) {
            BlockPos c = q.poll();
            if (goodSpot(p, c, target)) {
                ArrayList<BlockPos> out = new ArrayList<>();
                BlockPos cur = c;
                while (!cur.equals(start)) { out.add(0, cur); cur = parent.get(cur); }
                out.add(0, start);
                return out;
            }
            for (Direction d : H) {
                BlockPos n = c.offset(d);
                if (Math.abs(n.getX() - start.getX()) > 14 || Math.abs(n.getZ() - start.getZ()) > 14) continue;
                BlockPos nxt = null;
                if (walkable(n)) {
                    nxt = n;
                } else if (passable(c.up(2)) && walkable(n.up())) {
                    nxt = n.up();                                   // krok w górę
                } else if (passable(n) && passable(n.up())) {
                    for (int k = 1; k <= 3; k++) {                  // zejście w dół (do 3 bloków)
                        BlockPos m = n.down(k);
                        if (walkable(m)) { nxt = m; break; }
                        if (!passable(m)) break;
                    }
                }
                if (nxt != null && !parent.containsKey(nxt)) {
                    parent.put(nxt, c);
                    q.add(nxt);
                }
            }
        }
        return null;
    }

    /** true gdy doszliśmy do końca ścieżki. */
    private boolean followPath(ClientPlayerEntity p) {
        while (pathIdx < path.size()) {
            BlockPos n = path.get(pathIdx);
            boolean last = pathIdx == path.size() - 1;
            double dx = n.getX() + 0.5 - p.getX(), dz = n.getZ() + 0.5 - p.getZ();
            if (Math.hypot(dx, dz) < (last ? 0.25 : 0.5) && Math.abs(n.getY() - p.getY()) < 1.2) { pathIdx++; continue; }
            walkTo(new Vec3d(n.getX() + 0.5, n.getY(), n.getZ() + 0.5), false);
            return false;
        }
        return true;
    }

    private String scanInfo() {
        return "obsydianu w polu: " + scanTotal + ", pominięte: " + scanSkipped + (cfg.protectFrame ? ", ramka: " + scanFrame : "");
    }

    /** Nie kop bloku pod własnymi nogami, jeśli pod nim jest pustka albo lawa (spadek). */
    private boolean safeBreak(ClientPlayerEntity p, BlockPos t) {
        if (t.getY() >= p.getBlockPos().getY()) return true;
        if (Math.abs(t.getX() + 0.5 - p.getX()) >= 0.8 || Math.abs(t.getZ() + 0.5 - p.getZ()) >= 0.8) return true;
        BlockPos b = t.down();
        BlockState below = mc.world.getBlockState(b);
        return !below.getCollisionShape(mc.world, b).isEmpty() && !below.getFluidState().isIn(FluidTags.LAVA);
    }

    /** Pole z /pole-1 i /pole-2 ma pierwszeństwo; gdy puste lub niezaładowane, szuka obsydianu wokół siebie. */
    private BlockPos pickTarget(ClientPlayerEntity p) {
        BlockPos a = cfg.pole1Pos(), b = cfg.pole2Pos();
        Vec3d eye = p.getEyePos();
        BlockPos bestVis = null, bestAny = null;
        double dv = Double.MAX_VALUE, da = Double.MAX_VALUE;
        BlockPos.Mutable m = new BlockPos.Mutable();
        scanTotal = scanSkipped = scanFrame = 0;

        if (a != null && b != null) {
            int x1 = Math.min(a.getX(), b.getX()), x2 = Math.max(a.getX(), b.getX());
            int y1 = Math.min(a.getY(), b.getY()), y2 = Math.max(a.getY(), b.getY());
            int z1 = Math.min(a.getZ(), b.getZ()), z2 = Math.max(a.getZ(), b.getZ());
            x1 -= MARGIN; x2 += MARGIN; y1 -= MARGIN; y2 += MARGIN; z1 -= MARGIN; z2 += MARGIN;
            long vol = (long) (x2 - x1 + 1) * (y2 - y1 + 1) * (z2 - z1 + 1);
            if (vol > 300_000) { stop("Pole za duże (>300 000 bloków)"); return null; }
            for (int x = x1; x <= x2; x++)
                for (int y = y1; y <= y2; y++)
                    for (int z = z1; z <= z2; z++) {
                        m.set(x, y, z);
                        if (!mc.world.getBlockState(m).isOf(Blocks.OBSIDIAN)) continue;
                        scanTotal++;
                        if (skip.contains(m)) { scanSkipped++; continue; }
                        if (cfg.protectFrame && isPortalFrame(m)) { scanFrame++; continue; }
                        double d = eye.squaredDistanceTo(Vec3d.ofCenter(m));
                        if (!exposed(m)) d += 10000; // zakopane na koniec kolejki
                        if (d < da) { da = d; bestAny = m.toImmutable(); }
                        if (d < REACH * REACH && d < dv && rayTo(p, m) != null) { dv = d; bestVis = m.toImmutable(); }
                    }
        }
        BlockPos r = bestVis != null ? bestVis : bestAny;
        if (r == null && cfg.autoDetect) r = autoTarget(p);
        return r;
    }

    /** Samodzielne wykrywanie obsydianu w promieniu 16 bloków (z pominięciem ramek portali). */
    private BlockPos autoTarget(ClientPlayerEntity p) {
        BlockPos c = p.getBlockPos();
        BlockPos best = null;
        double bd = Double.MAX_VALUE;
        BlockPos.Mutable m = new BlockPos.Mutable();
        for (int dx = -16; dx <= 16; dx++)
            for (int dy = -8; dy <= 8; dy++)
                for (int dz = -16; dz <= 16; dz++) {
                    m.set(c.getX() + dx, c.getY() + dy, c.getZ() + dz);
                    if (!mc.world.getBlockState(m).isOf(Blocks.OBSIDIAN)) continue;
                    if (skip.contains(m) || (cfg.protectFrame && isPortalFrame(m))) continue;
                    double d = m.getSquaredDistance(c) + (exposed(m) ? 0 : 10000);
                    if (d < bd) { bd = d; best = m.toImmutable(); }
                }
        return best;
    }

    /** Ramka portalu (łącznie z rogami, które dotykają portalu tylko po przekątnej) - nie ruszamy, to droga powrotna. */
    private boolean isPortalFrame(BlockPos pos) {
        BlockPos.Mutable n = new BlockPos.Mutable();
        for (int dx = -1; dx <= 1; dx++)
            for (int dy = -1; dy <= 1; dy++)
                for (int dz = -1; dz <= 1; dz++) {
                    n.set(pos.getX() + dx, pos.getY() + dy, pos.getZ() + dz);
                    if (mc.world.getBlockState(n).isOf(Blocks.NETHER_PORTAL)) return true;
                }
        return false;
    }

    /** Blok ma przynajmniej jedną odkrytą ścianę (inaczej nie da się go wykopać samym kilofem w obsydian). */
    private boolean exposed(BlockPos pos) {
        for (Direction d : Direction.values()) {
            BlockPos n = pos.offset(d);
            if (mc.world.getBlockState(n).getCollisionShape(mc.world, n).isEmpty()) return true;
        }
        return false;
    }

    private boolean chunkLoaded(int cx, int cz) {
        return mc.world.getChunk(cx, cz, ChunkStatus.FULL, false) != null;
    }

    private boolean fieldLoaded() {
        BlockPos a = cfg.pole1Pos(), b = cfg.pole2Pos();
        if (a == null || b == null) return true;
        for (int cx = Math.min(a.getX(), b.getX()) >> 4; cx <= Math.max(a.getX(), b.getX()) >> 4; cx++)
            for (int cz = Math.min(a.getZ(), b.getZ()) >> 4; cz <= Math.max(a.getZ(), b.getZ()) >> 4; cz++)
                if (!chunkLoaded(cx, cz)) return false;
        return true;
    }

    /** Pole za daleko (niezaładowane) - idź w jego stronę, aż się pojawi. */
    private void approachField(ClientPlayerEntity p) {
        BlockPos a = cfg.pole1Pos(), b = cfg.pole2Pos();
        if (a == null || b == null || fieldLoaded()) return;
        Vec3d c = new Vec3d((a.getX() + b.getX()) / 2.0 + 0.5, p.getY(), (a.getZ() + b.getZ()) / 2.0 + 0.5);
        if (Math.hypot(c.x - p.getX(), c.z - p.getZ()) > 3) walkTo(c);
    }

    // ---------- zbieranie obsydianu z podłogi ----------

    /** Przed /home: jeśli na ziemi leży obsydian, zbierz go. */
    private void finishTrip(String why) {
        info(why);
        if (cfg.collect && inNether() && canPickup(mc.player) && !nearbyObsidian(mc.player).isEmpty()) {
            ignoredItems.clear();
            collectId = -1;
            target = null;
            go(Stage.COLLECT);
        } else {
            goHome(why);
        }
    }

    private void collect(ClientPlayerEntity p) {
        if (!inNether() || !canPickup(p) || ticks > 20 * 30) { goHome("Zebrano obsydian z podłogi"); return; }
        List<ItemEntity> items = nearbyObsidian(p);
        if (items.isEmpty()) { goHome("Zebrano obsydian z podłogi"); return; }
        ItemEntity best = null;
        double bd = Double.MAX_VALUE;
        for (ItemEntity e : items) {
            double d = p.squaredDistanceTo(e);
            if (d < bd) { bd = d; best = e; }
        }
        if (collectId != best.getId()) { collectId = best.getId(); collectTicks = 0; }
        if (++collectTicks > 20 * 6) { ignoredItems.add(best.getId()); collectId = -1; return; }
        if (!walkTo(best.getPos())) { ignoredItems.add(best.getId()); collectId = -1; }
    }

    private List<ItemEntity> nearbyObsidian(ClientPlayerEntity p) {
        BlockPos a = cfg.pole1Pos(), b = cfg.pole2Pos();
        Box box;
        if (a != null && b != null) {
            box = new Box(Math.min(a.getX(), b.getX()), Math.min(a.getY(), b.getY()), Math.min(a.getZ(), b.getZ()),
                    Math.max(a.getX(), b.getX()) + 1, Math.max(a.getY(), b.getY()) + 1, Math.max(a.getZ(), b.getZ()) + 1).expand(8);
        } else {
            box = p.getBoundingBox().expand(16);
        }
        return mc.world.getEntitiesByClass(ItemEntity.class, box,
                e -> e.getStack().isOf(Items.OBSIDIAN) && !ignoredItems.contains(e.getId()));
    }

    private boolean canPickup(ClientPlayerEntity p) {
        for (int i = 0; i < 36; i++) {
            ItemStack s = p.getInventory().getStack(i);
            if (s.isEmpty()) return true;
            if (s.isOf(Items.OBSIDIAN) && s.getCount() < s.getMaxCount()) return true;
        }
        return false;
    }

    private void sendRepair(ClientPlayerEntity p) {
        p.getInventory().selectedSlot = 0;
        p.networkHandler.sendChatCommand("repair");
        repairTicks = 0;
        info("Wysłano /repair");
        p.sendMessage(Text.literal("[ObsBot] Wysłano /repair").formatted(Formatting.GRAY), false);
    }

    // ---------- pomocnicze ----------

    private BlockHitResult rayTo(ClientPlayerEntity p, BlockPos t) {
        BlockHitResult r = mc.world.raycast(new RaycastContext(p.getEyePos(), Vec3d.ofCenter(t),
                RaycastContext.ShapeType.COLLIDER, RaycastContext.FluidHandling.NONE, p));
        if (r.getType() == HitResult.Type.BLOCK && r.getBlockPos().equals(t)) return r;
        return null;
    }

    private void lookAt(Vec3d t) {
        ClientPlayerEntity p = mc.player;
        Vec3d e = p.getEyePos();
        double dx = t.x - e.x, dy = t.y - e.y, dz = t.z - e.z;
        double h = Math.sqrt(dx * dx + dz * dz);
        p.setYaw((float) (MathHelper.atan2(dz, dx) * 180.0 / Math.PI) - 90f);
        p.setPitch((float) -(MathHelper.atan2(dy, h) * 180.0 / Math.PI));
    }

    /** Idzie w stronę punktu. Zwraca false, gdy przed botem jest lawa/dziura (wtedy nie idzie). */
    private boolean walkTo(Vec3d t) { return walkTo(t, true); }

    private boolean walkTo(Vec3d t, boolean checkDanger) {
        ClientPlayerEntity p = mc.player;
        double dx = t.x - p.getX(), dz = t.z - p.getZ();
        float yaw = (float) (MathHelper.atan2(dz, dx) * 180.0 / Math.PI) - 90f;
        p.setYaw(yaw);
        p.setPitch(10f);
        double r = Math.toRadians(yaw);
        if (checkDanger && cfg.lavaStop && danger(p, -Math.sin(r), Math.cos(r))) {
            release();
            return false;
        }
        mc.options.forwardKey.setPressed(true);
        mc.options.jumpKey.setPressed(p.horizontalCollision && p.isOnGround());
        walking = true;
        return true;
    }

    private boolean danger(ClientPlayerEntity p, double dx, double dz) {
        BlockPos a = BlockPos.ofFloored(p.getX() + dx * 1.2, p.getY(), p.getZ() + dz * 1.2);
        for (int dy = -1; dy <= 1; dy++) {
            if (mc.world.getBlockState(a.up(dy)).getFluidState().isIn(FluidTags.LAVA)) return true;
        }
        return mc.world.getBlockState(a.down()).isAir()
                && mc.world.getBlockState(a.down(2)).isAir()
                && mc.world.getBlockState(a.down(3)).isAir();
    }

    private void release() {
        mc.options.forwardKey.setPressed(false);
        mc.options.jumpKey.setPressed(false);
    }

    private boolean inNether() { return mc.world != null && mc.world.getRegistryKey() == World.NETHER; }

    private boolean inPortal(ClientPlayerEntity p) {
        BlockPos b = p.getBlockPos();
        return mc.world.getBlockState(b).isOf(Blocks.NETHER_PORTAL) || mc.world.getBlockState(b.up()).isOf(Blocks.NETHER_PORTAL);
    }

    private static boolean goodPick(ItemStack s) {
        return !s.isEmpty() && (s.isOf(Items.DIAMOND_PICKAXE) || s.isOf(Items.NETHERITE_PICKAXE));
    }

    private static boolean pickOk(ItemStack s) {
        return goodPick(s) && (s.getMaxDamage() - s.getDamage()) > 50;
    }

    private int obsStacks(ClientPlayerEntity p) {
        int n = 0;
        for (int i = 0; i < 36; i++) if (p.getInventory().getStack(i).isOf(Items.OBSIDIAN)) n++;
        return n;
    }

    private int emptySlots(ClientPlayerEntity p) {
        int n = 0;
        for (int i = 0; i < 36; i++) if (p.getInventory().getStack(i).isEmpty()) n++;
        return n;
    }

    private boolean needDeposit(ClientPlayerEntity p) {
        int o = obsStacks(p);
        return o >= cfg.depositStacks || (o > 0 && emptySlots(p) == 0);
    }
}
