package com.example.addon;

import baritone.api.BaritoneAPI;
import baritone.api.IBaritone;
import baritone.api.pathing.goals.GoalBlock;
import baritone.api.pathing.goals.GoalNear;
import baritone.api.process.ICustomGoalProcess;
import meteordevelopment.meteorclient.events.render.Render3DEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.renderer.ShapeMode;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.DoubleSetting;
import meteordevelopment.meteorclient.settings.IntSetting;
import meteordevelopment.meteorclient.settings.KeybindSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.settings.StringListSetting;
import meteordevelopment.meteorclient.settings.StringSetting;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.utils.misc.Keybind;
import meteordevelopment.meteorclient.utils.player.FindItemResult;
import meteordevelopment.meteorclient.utils.player.InvUtils;
import meteordevelopment.meteorclient.utils.render.color.SettingColor;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.ItemTags;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Interaction;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static meteordevelopment.meteorclient.MeteorClient.mc;

public class BlockLoopModule extends Module {
    private static final int CATEGORY_COUNT = 4;

    private static final class PathPoint {
        final BlockPos walk;   // null bei Kamera-Still-Einträgen
        BlockPos look;         // null bei Kamera-Still-Einträgen
        final boolean camera;
        final float camYaw, camPitch;

        PathPoint(BlockPos walk, BlockPos look) {
            this.walk = walk;
            this.look = look;
            this.camera = false;
            this.camYaw = 0.0f;
            this.camPitch = 0.0f;
        }

        PathPoint(float camYaw, float camPitch) {
            this.walk = null;
            this.look = null;
            this.camera = true;
            this.camYaw = camYaw;
            this.camPitch = camPitch;
        }
    }

    // ---- Zustand ----
    private final List<List<PathPoint>> categories = new ArrayList<>();
    private int activeCategory = 0;
    private int currentPoint = 0;
    private boolean running = false;
    private boolean walking = true;
    private boolean goalSet = false;
    private int lookTicks = 0;
    private int postLookWaitTicks = 0;
    private boolean lookFinished = false;
    private int announcedPoint = -1;
    private boolean haveLastPos = false;

    // Mob-Kampf
    private boolean fighting;
    private Entity fightTarget;
    private int fightTicks;
    private int mobCooldown;
    private int scanCounter;
    private boolean fightGoalActive;
    private long mobTick;
    private final Map<Integer, double[]> tracked = new HashMap<>();
    private boolean writingSetting = false;

    private double lastX, lastZ, lastPlayerY;
    private boolean initialCenterPending;
    private boolean descentFreeze;
    private float descentYaw, descentPitch;
    private double postDescentDistance;

    // Kamera stillhalten (eigene Einträge in der Reihe)
    private boolean holdingCamera;
    private float holdYaw, holdPitch;
    private boolean holdTargetSet;
    private float holdTargetYaw, holdTargetPitch;

    // ---- Einstellungen ----
    private final SettingGroup sgControl = settings.createGroup("Steuerung");
    private final SettingGroup sgMobs = settings.createGroup("Mobs");
    private final SettingGroup[] sgCategories = new SettingGroup[CATEGORY_COUNT];

    private final Setting<Boolean> rightClickHold;
    private final Setting<Boolean> autoBreak;
    private final Setting<Boolean> freezeOnDescent;
    private final Setting<Boolean> freezeWhenTargetLower;
    private final Setting<Double> descentHoldDistance;
    private final Setting<Boolean> baritoneFreeLook;
    private final Setting<Boolean> killMobs;
    private final Setting<Double> mobRange;
    private final Setting<Boolean> hostileOnly;
    private final Setting<Boolean> interactionMobs;
    private final Setting<Boolean> onlyMoving;
    private final Setting<Boolean> debugMobs;
    private final Setting<List<String>> mobTypes;
    private final Setting<Keybind> toggleMobKey;
    private final Setting<Keybind> listMobsKey;
    private final Setting<Double> fightTimeout;
    private final Setting<Integer> selectedCategory;
    private final Setting<Double> rotationSpeed;
    private final Setting<Double> rotationSmoothing;
    private final Setting<Keybind> saveWalkKey;
    private final Setting<Keybind> saveLookKey;
    private final Setting<Keybind> toggleLoopKey;
    private final Setting<Keybind> holdCameraKey;

    private final Setting<String>[] categoryNames;
    private final Setting<List<String>>[] savedPoints;
    private final Setting<Double>[] lookWaitSeconds;

    @SuppressWarnings("unchecked")
    public BlockLoopModule() {
        super(AddonTemplate.CATEGORY, "block-loop",
            "Abarbeitung der gespeicherten Punkte in fester Reihenfolge: Laufen + Stehen, Angucken, 0,9 Sekunden warten, nächster Punkt.");

        categoryNames = (Setting<String>[]) new Setting[CATEGORY_COUNT];
        savedPoints = (Setting<List<String>>[]) new Setting[CATEGORY_COUNT];
        lookWaitSeconds = (Setting<Double>[]) new Setting[CATEGORY_COUNT];

        for (int i = 0; i < CATEGORY_COUNT; i++) categories.add(new ArrayList<>());

        rightClickHold = sgControl.add(new BoolSetting.Builder()
            .name("right-click-hold")
            .description("Beim Warten am Look-Punkt Rechtsklick dauerhaft gedrückt halten.")
            .defaultValue(false)
            .build());

        autoBreak = sgControl.add(new BoolSetting.Builder()
            .name("auto-break")
            .description("Baut den angesehenen Block direkt ab, auch bei offenem Menü (ESC, Inventar). Funktioniert nur auf Servern, im Einzelspieler pausiert das Spiel im Menü.")
            .defaultValue(true)
            .build());

        freezeOnDescent = sgControl.add(new BoolSetting.Builder()
            .name("freeze-on-descent")
            .description("Beim Runtergehen/Fallen die Blickrichtung festhalten, statt der Bewegung zu folgen.")
            .defaultValue(true)
            .build());

        freezeWhenTargetLower = sgControl.add(new BoolSetting.Builder()
            .name("freeze-when-target-lower")
            .description("Blickrichtung schon festhalten, sobald das Ziel tiefer liegt als du. Sonst erst, wenn du wirklich fällst.")
            .defaultValue(true)
            .build());

        descentHoldDistance = sgControl.add(new DoubleSetting.Builder()
            .name("descent-hold-distance")
            .description("Wie viele Blöcke nach der Landung die Blickrichtung noch festgehalten wird.")
            .defaultValue(3.0)
            .min(0.0)
            .max(10.0)
            .sliderRange(0.0, 10.0)
            .build());

        baritoneFreeLook = sgControl.add(new BoolSetting.Builder()
            .name("baritone-free-look")
            .description("Baritone dreht nur serverseitig, nicht deine Kamera (verhindert Ruckeln). Wird beim Loop-Start gesetzt.")
            .defaultValue(true)
            .build());

        killMobs = sgMobs.add(new BoolSetting.Builder()
            .name("kill-mobs")
            .description("Ist ein Mob in der Nähe, baut er den letzten Block ab, wechselt aufs Schwert, tötet ihn und macht weiter.")
            .defaultValue(true)
            .build());

        mobRange = sgMobs.add(new DoubleSetting.Builder()
            .name("mob-range")
            .description("Ab welcher Entfernung (Blöcke) ein Mob bekämpft wird. 16 = ca. 1 Chunk.")
            .defaultValue(16.0)
            .min(4.0)
            .max(48.0)
            .sliderRange(4.0, 48.0)
            .build());

        hostileOnly = sgMobs.add(new BoolSetting.Builder()
            .name("hostile-only")
            .description("Bei normalen Minecraft-Mobs nur feindliche bekämpfen (Zombies, Skelette usw.), keine Tiere oder Dorfbewohner.")
            .defaultValue(true)
            .build());

        interactionMobs = sgMobs.add(new BoolSetting.Builder()
            .name("interaction-mobs")
            .description("Server-Mobs erkennen, die als Interaction-Entity (unsichtbare Hitbox) laufen.")
            .defaultValue(true)
            .build());

        onlyMoving = sgMobs.add(new BoolSetting.Builder()
            .name("only-moving")
            .description("Interaction-Entities nur dann als Mob werten, wenn sie sich bewegen. So werden feste Hitboxen wie Arbeiter oder Menüs nicht angegriffen.")
            .defaultValue(true)
            .build());

        mobTypes = sgMobs.add(new StringListSetting.Builder()
            .name("mob-list")
            .description("Welche Interaction-Mobs er angreift (Kennung = Größe, ggf. mit Name). Leer = alle bewegten. Mit der Taste toggle-mob hinzufügen/entfernen.")
            .defaultValue(new ArrayList<>())
            .build());

        toggleMobKey = sgMobs.add(new KeybindSetting.Builder()
            .name("toggle-mob")
            .description("Sieh einen Mob an und drück die Taste: Er wird zur Mob-Liste hinzugefügt bzw. entfernt.")
            .defaultValue(Keybind.none())
            .action(this::toggleMobType)
            .build());

        listMobsKey = sgMobs.add(new KeybindSetting.Builder()
            .name("list-mobs")
            .description("Zeigt im Chat alle Interaction-Arten in der Nähe und welche in der Mob-Liste stehen.")
            .defaultValue(Keybind.none())
            .action(this::listMobTypes)
            .build());

        debugMobs = sgMobs.add(new BoolSetting.Builder()
            .name("debug-mobs")
            .description("Zeigt alle 2 Sekunden Interaction-Entities in der Nähe im Chat (Größe, Entfernung, bewegt sich). Zum Einstellen.")
            .defaultValue(false)
            .build());

        fightTimeout = sgMobs.add(new DoubleSetting.Builder()
            .name("fight-timeout")
            .description("Schafft er einen Mob nicht in dieser Zeit (Sekunden), bricht er den Kampf ab und macht weiter.")
            .defaultValue(15.0)
            .min(3.0)
            .max(60.0)
            .sliderRange(3.0, 60.0)
            .build());

        selectedCategory = sgControl.add(new IntSetting.Builder()
            .name("selected-category")
            .description("Aktive Kategorie 1-4.")
            .defaultValue(1)
            .min(1)
            .max(CATEGORY_COUNT)
            .sliderRange(1, CATEGORY_COUNT)
            .build());

        rotationSpeed = sgControl.add(new DoubleSetting.Builder()
            .name("rotation-speed")
            .description("Maximale Drehung pro Tick beim sanften Ausrichten.")
            .defaultValue(10.0)
            .min(0.0)
            .max(20.0)
            .sliderRange(0.0, 20.0)
            .build());

        rotationSmoothing = sgControl.add(new DoubleSetting.Builder()
            .name("rotation-smoothing")
            .description("Wie weich die Kamera zum Ziel dreht.")
            .defaultValue(0.5)
            .min(0.0)
            .max(2.0)
            .sliderRange(0.0, 2.0)
            .build());

        saveWalkKey = sgControl.add(new KeybindSetting.Builder()
            .name("save-walk-stand")
            .description("Speichert die aktuelle Blockposition als Lauf + Stehen Punkt.")
            .defaultValue(Keybind.none())
            .action(this::saveWalkPoint)
            .build());

        saveLookKey = sgControl.add(new KeybindSetting.Builder()
            .name("save-look")
            .description("Speichert den aktuell angesehenen Block als Angucken-Ziel für den zuletzt gespeicherten Punkt.")
            .defaultValue(Keybind.none())
            .action(this::saveLookPoint)
            .build());

        holdCameraKey = sgControl.add(new KeybindSetting.Builder()
            .name("kamera-stillhalten")
            .description("Fügt einen eigenen Kamera-Still-Eintrag in die Reihe ein und speichert die aktuelle Blickrichtung. Der Weg zum nächsten Punkt läuft dann mit starrer Kamera, danach wird dieser Punkt normal angeguckt.")
            .defaultValue(Keybind.none())
            .action(this::addCameraHold)
            .build());

        toggleLoopKey = sgControl.add(new KeybindSetting.Builder()
            .name("toggle-loop")
            .description("Startet/stoppt das Abfahren der ausgewählten Kategorie.")
            .defaultValue(Keybind.none())
            .action(this::toggleLoop)
            .build());

        String[] defaultNames = {"Eisinsel", "Pirateninsel", "Wüsteninsel", "Dschungelinsel"};

        for (int i = 0; i < CATEGORY_COUNT; i++) {
            final int index = i;
            sgCategories[i] = settings.createGroup("Kategorie " + (i + 1));

            categoryNames[i] = sgCategories[i].add(new StringSetting.Builder()
                .name("name")
                .description("Name der Kategorie. Kann jederzeit geändert werden.")
                .defaultValue(defaultNames[i])
                .build());

            savedPoints[i] = sgCategories[i].add(new StringListSetting.Builder()
                .name("saved-points")
                .description("Lauf + Stehen und Angucken Punkte dieser Kategorie. Der Reset unten löscht alles dieser Kategorie.")
                .defaultValue(new ArrayList<>())
                .onChanged(list -> {
                    if (writingSetting) return;
                    loadCategory(index);
                    if (index == activeCategory && categories.get(index).isEmpty()) {
                        stopLoop();
                        resetTraversal();
                    }
                })
                .build());

            lookWaitSeconds[i] = sgCategories[i].add(new DoubleSetting.Builder()
                .name("wait-time")
                .description("Wartezeit nach dem Angucken in Sekunden (0,0 bis 10,0).")
                .defaultValue(0.7)
                .min(0.0)
                .max(10.0)
                .sliderRange(0.0, 10.0)
                .build());
        }
    }

    // ---- Lebenszyklus ----

    @Override
    public void onActivate() {
        syncActiveCategory();
        currentPoint = 0;
        running = false;
        walking = true;
        goalSet = false;
        lookTicks = 0;
        postLookWaitTicks = 0;
        lookFinished = false;
        announcedPoint = -1;
        haveLastPos = false;
        info("Block Loop bereit. Aktive Kategorie: %d (%s).", activeCategory + 1, categoryNames[activeCategory].get());
    }

    @Override
    public void onDeactivate() {
        holdingCamera = false;
        holdTargetSet = false;
        releaseRightClick();
        stopLoop();
    }

    @EventHandler
    private void onTick(TickEvent.Post event) {
        LocalPlayer player = mc.player;
        if (player == null || mc.level == null) return;

        mobTick++;
        if (killMobs.get() && mobTick % 5 == 0) trackInteractions(player);

        syncActiveCategory();
        if (!running) return;

        if (mobCooldown > 0) mobCooldown--;
        if (fighting) {
            tickFight(player);
            return;
        }

        List<PathPoint> list = categories.get(activeCategory);
        if (list.isEmpty()) {
            info("Kategorie %d ist leer.", activeCategory + 1);
            stopLoop();
            return;
        }
        if (currentPoint >= list.size()) currentPoint = 0;

        // Kamera-Still-Einträge sind keine Laufpunkte: Blickrichtung merken, sofort weiter zum nächsten Eintrag.
        int guard = 0;
        while (list.get(currentPoint).camera) {
            if (guard++ >= list.size()) {
                info("Kategorie %d hat keinen Laufen + Stehen Punkt.", activeCategory + 1);
                stopLoop();
                return;
            }
            PathPoint marker = list.get(currentPoint);
            holdTargetYaw = marker.camYaw;
            holdTargetPitch = marker.camPitch;
            holdTargetSet = true;
            initialCenterPending = false;
            info("Punkt %d/%d: Kamera Still (Yaw %.1f, Pitch %.1f) -> nächster Weg mit starrer Kamera.",
                currentPoint + 1, list.size(), marker.camYaw, marker.camPitch);
            currentPoint++;
            if (currentPoint >= list.size()) {
                currentPoint = 0;
                info("Kategorie %d komplett abgefahren -> wieder von vorne.", activeCategory + 1);
            }
            announcedPoint = -1;
        }

        PathPoint point = list.get(currentPoint);
        if (announcedPoint != currentPoint) {
            announcedPoint = currentPoint;
            info("Punkt %d/%d: Laufen + Stehen zu %s%s.", currentPoint + 1, list.size(), point.walk.toShortString(),
                holdTargetSet ? " (Kamera starr)" : "");
        }

        if (walking) tickWalking(point, player);
        else tickLooking(point, player);
    }

    @EventHandler
    private void onTickPre(TickEvent.Pre event) {
        // Gefrorene Blickrichtung schon vor dem Spieler-Tick setzen, damit die Kamera nicht zwischen zwei Werten ruckelt.
        LocalPlayer player = mc.player;
        if (player == null || !running || !walking || fighting) return;
        if (holdingCamera) {
            player.setYRot(holdYaw);
            player.setXRot(holdPitch);
            return;
        }
        if (!descentFreeze) return;
        player.setYRot(descentYaw);
        player.setXRot(descentPitch);
    }

    @EventHandler
    private void onRender3d(Render3DEvent event) {
        if (running && walking && !fighting && holdingCamera && mc.player != null) {
            mc.player.setYRot(holdYaw);
            mc.player.setXRot(holdPitch);
        }

        // Beim Start einmal direkt zur Blockmitte des aktuellen Angucken-Ziels drehen.
        if (running && initialCenterPending) {
            LocalPlayer player = mc.player;
            List<PathPoint> current = categories.get(activeCategory);
            if (player != null && currentPoint < current.size()) {
                BlockPos look = current.get(currentPoint).look;
                if (look != null) {
                    player.setYRot(yawTo(look, player));
                    player.setXRot(pitchTo(look, player));
                    initialCenterPending = false;
                }
            }
        }

        // LED-Markierung der Angucken-Blöcke.
        for (PathPoint point : categories.get(activeCategory)) {
            if (point.look != null) {
                event.renderer.box(point.look,
                    new SettingColor(0, 255, 255, 0),
                    new SettingColor(0, 255, 255, 255),
                    ShapeMode.Lines, 0);
            }
        }
    }

    // ---- Laufen / Angucken ----

    private void tickWalking(PathPoint point, LocalPlayer player) {
        if (checkMobs(player, false)) return;

        double dx = point.walk.getX() + 0.5 - player.getX();
        double dy = point.walk.getY() + 0.5 - player.getEyeY();
        double dz = point.walk.getZ() + 0.5 - player.getZ();
        double distSq = dx * dx + dz * dz;

        IBaritone baritone = BaritoneAPI.getProvider().getPrimaryBaritone();
        ICustomGoalProcess goalProcess = baritone.getCustomGoalProcess();

        if (distSq <= 1.0 && Math.abs(dy) <= 2.0) {
            if (goalSet) goalProcess.setGoal(null);
            goalSet = false;
            walking = false;
            lookTicks = 0;
            postLookWaitTicks = 0;
            lookFinished = false;
            descentFreeze = false;
            postDescentDistance = 0.0;
            holdingCamera = false;
            holdTargetSet = false;
            info("Punkt %d/%d erreicht -> Angucken wird aktiviert.", currentPoint + 1, categories.get(activeCategory).size());

            lastPlayerY = player.getEyeY();
            haveLastPos = true;
            return;
        }

        if (!goalSet) {
            goalProcess.setGoalAndPath(new GoalBlock(point.walk));
            goalSet = true;
            haveLastPos = false;
        }

        if (holdTargetSet) {
            if (!holdingCamera) {
                holdYaw = player.getYRot();
                holdPitch = player.getXRot();
                holdingCamera = true;
            }
            // Sanft zur gespeicherten Blickrichtung drehen und dort halten, bis der Punkt erreicht ist.
            rotateYawPitch(holdTargetYaw, holdTargetPitch, player);
            holdYaw = player.getYRot();
            holdPitch = player.getXRot();
        } else {
            holdingCamera = false;
            holdTargetSet = false;
            if (haveLastPos) updateViewWhileWalking(point, player);
        }
        lastX = player.getX();
        lastZ = player.getZ();
        lastPlayerY = player.getEyeY();
        haveLastPos = true;
    }

    private void tickLooking(PathPoint point, LocalPlayer player) {
        IBaritone baritone = BaritoneAPI.getProvider().getPrimaryBaritone();
        ICustomGoalProcess goalProcess = baritone.getCustomGoalProcess();
        if (goalSet) goalProcess.setGoal(null);
        goalSet = false;

        smoothLookAt(point.look, player);
        lookTicks++;

        int size = categories.get(activeCategory).size();
        if (lookTicks == 1) {
            info("Punkt %d/%d: Angucken -> %s.", currentPoint + 1, size, point.look.toShortString());
        }

        float yawDiff = Math.abs(wrap(yawTo(point.look, player) - player.getYRot()));
        float pitchDiff = Math.abs(pitchTo(point.look, player) - player.getXRot());

        if (!lookFinished && yawDiff <= 2.0f && pitchDiff <= 2.0f) {
            lookFinished = true;
            postLookWaitTicks = 0;
            info("Punkt %d/%d: Angucken fertig -> eingestellte Wartezeit warten.", currentPoint + 1, size);
        }

        if (!lookFinished) return;

        tickRightClick(point, player);
        postLookWaitTicks++;

        if (postLookWaitTicks >= getLookWaitTicks()) {
            info("Punkt %d/%d: Wartezeit vorbei -> nächster Punkt.", currentPoint + 1, size);
            mc.options.keyAttack.setDown(false);
            advancePoint();
            // Letzter Block ist abgebaut: jetzt ggf. einen Mob in der Nähe bekämpfen.
            checkMobs(player, true);
        }
    }

    private void advancePoint() {
        releaseRightClick();
        currentPoint++;
        if (currentPoint >= categories.get(activeCategory).size()) {
            currentPoint = 0;
            info("Kategorie %d komplett abgefahren -> wieder von vorne.", activeCategory + 1);
        }
        walking = true;
        goalSet = false;
        lookTicks = 0;
        postLookWaitTicks = 0;
        lookFinished = false;
        announcedPoint = -1;
        haveLastPos = false;
        descentFreeze = false;
        postDescentDistance = 0.0;
        holdingCamera = false;
        holdTargetSet = false;
    }

    /**
     * Beim Laufen in Bewegungsrichtung drehen. Beim Runtergehen oder Fallen wird die Blickrichtung
     * dagegen festgehalten (und noch ein Stück nach der Landung), damit die Kamera nicht herumzuckt.
     */
    private void updateViewWhileWalking(PathPoint point, LocalPlayer player) {
        double dx = player.getX() - lastX;
        double dz = player.getZ() - lastZ;
        double dy = player.getEyeY() - lastPlayerY;

        boolean dropping = dy < -0.03;
        boolean targetLower = freezeWhenTargetLower.get() && point.walk.getY() < player.blockPosition().getY();

        if (freezeOnDescent.get() && (dropping || targetLower)) {
            if (!descentFreeze) {
                descentYaw = player.getYRot();
                descentPitch = player.getXRot();
                descentFreeze = true;
            }
            postDescentDistance = 0.0;
            player.setYRot(descentYaw);
            player.setXRot(descentPitch);
            return;
        }

        if (descentFreeze) {
            postDescentDistance += Math.sqrt(dx * dx + dz * dz);
            if (postDescentDistance < descentHoldDistance.get()) {
                player.setYRot(descentYaw);
                player.setXRot(descentPitch);
                return;
            }
            descentFreeze = false;
        }

        if (dx * dx + dz * dz >= 4.0E-4) {
            double targetYaw = Math.toDegrees(Math.atan2(-dx, dz));
            rotateYaw((float) targetYaw, player);
        }
    }

    // ---- Mobs bekämpfen ----

    /** Prüft alle paar Ticks, ob ein Mob in der Nähe ist, und startet ggf. den Kampf. true = Kampf läuft jetzt. */
    private boolean checkMobs(LocalPlayer player, boolean force) {
        if (!killMobs.get() || fighting || mobCooldown > 0) return false;
        if (!force && ++scanCounter % 5 != 0) return false;

        Entity mob = findMob(player);
        if (mob == null) return false;
        return startFight(mob);
    }

    private Entity findMob(LocalPlayer player) {
        if (mc.level == null) return null;

        double range = mobRange.get();
        double best = range * range;
        Entity bestEntity = null;

        for (Entity entity : mc.level.entitiesForRendering()) {
            if (entity == player || !entity.isAlive()) continue;

            boolean candidate;
            if (entity instanceof Interaction) {
                boolean listEmpty = mobTypes.get().isEmpty();
                if (listEmpty) candidate = interactionMobs.get() && (!onlyMoving.get() || isMoving(entity));
                else candidate = interactionMobs.get() && mobTypes.get().contains(signature(entity));
            } else if (entity instanceof Mob) {
                candidate = !hostileOnly.get() || entity instanceof Enemy;
            } else {
                candidate = false;
            }
            if (!candidate) continue;

            double distSq = entity.distanceToSqr(player);
            if (distSq < best) {
                best = distSq;
                bestEntity = entity;
            }
        }
        return bestEntity;
    }

    /** Merkt sich die Positionen aller Interaction-Entities in der Nähe, um bewegte (= Mobs) zu erkennen. */
    private void trackInteractions(LocalPlayer player) {
        if (mc.level == null) return;

        double range = Math.max(32.0, mobRange.get() * 1.5);
        double rangeSq = range * range;
        Set<Integer> seen = new HashSet<>();
        boolean debug = debugMobs.get() && mobTick % 40 == 0;

        for (Entity entity : mc.level.entitiesForRendering()) {
            if (!(entity instanceof Interaction) || !entity.isAlive()) continue;
            double distSq = entity.distanceToSqr(player);
            if (distSq > rangeSq) continue;

            int id = entity.getId();
            seen.add(id);
            double[] record = tracked.get(id);
            if (record == null) {
                tracked.put(id, new double[] {entity.getX(), entity.getY(), entity.getZ(), -1000.0});
                record = tracked.get(id);
            } else {
                double mx = entity.getX() - record[0];
                double my = entity.getY() - record[1];
                double mz = entity.getZ() - record[2];
                if (mx * mx + my * my + mz * mz > 0.0025) record[3] = mobTick;
                record[0] = entity.getX();
                record[1] = entity.getY();
                record[2] = entity.getZ();
            }

            if (debug) {
                info("Interaction #%d: Entfernung %.1f, Kennung \"%s\", bewegt sich: %s%s",
                    id, Math.sqrt(distSq), signature(entity), isMoving(entity) ? "ja" : "nein",
                    mobTypes.get().contains(signature(entity)) ? " [in Liste]" : "");
            }
        }
        tracked.keySet().retainAll(seen);
    }

    /** Hat sich der Entity in den letzten 3 Sekunden bewegt? */
    private boolean isMoving(Entity entity) {
        double[] record = tracked.get(entity.getId());
        return record != null && record[3] > 0 && mobTick - record[3] < 60;
    }

    private boolean startFight(Entity mob) {
        FindItemResult sword = InvUtils.findInHotbar(stack -> stack.is(ItemTags.SWORDS));
        if (!sword.found()) {
            info("Mob in der Nähe, aber kein Schwert in der Hotbar.");
            mobCooldown = 200;
            return false;
        }

        fighting = true;
        fightTarget = mob;
        fightTicks = 0;
        fightGoalActive = false;
        InvUtils.swap(sword.slot(), true);

        releaseRightClick();
        mc.options.keyAttack.setDown(false);
        holdingCamera = false;
        try {
            BaritoneAPI.getProvider().getPrimaryBaritone().getCustomGoalProcess().setGoal(null);
        } catch (Throwable ignored) {
        }
        goalSet = false;

        info("Mob in der Nähe (%s): Schwert in die Hand, Kampf.", mob.getName().getString());
        return true;
    }

    private void tickFight(LocalPlayer player) {
        fightTicks++;

        if (fightTarget == null || !fightTarget.isAlive() || fightTarget.isRemoved()) {
            Entity next = findMob(player);
            if (next == null) {
                endFight(false);
                return;
            }
            fightTarget = next;
            fightTicks = 0;
        }

        if (fightTicks > Math.round(fightTimeout.get() * 20.0)) {
            info("Kampf abgebrochen (zu lange).");
            endFight(true);
            return;
        }

        double dist = player.distanceTo(fightTarget) - fightTarget.getBbWidth() * 0.5;
        try {
            ICustomGoalProcess goalProcess = BaritoneAPI.getProvider().getPrimaryBaritone().getCustomGoalProcess();
            if (dist > 2.8) {
                if (fightTicks % 10 == 1) {
                    goalProcess.setGoalAndPath(new GoalNear(fightTarget.blockPosition(), 1));
                    fightGoalActive = true;
                }
            } else if (fightGoalActive) {
                goalProcess.setGoal(null);
                fightGoalActive = false;
            }
        } catch (Throwable ignored) {
        }

        lookAtEntity(player, fightTarget);

        if (dist <= 3.2 && mc.gameMode != null && player.getAttackStrengthScale(0.5f) >= 0.95f) {
            mc.gameMode.attack(player, fightTarget);
            player.swing(InteractionHand.MAIN_HAND);
        }
    }

    private void endFight(boolean aborted) {
        fighting = false;
        fightTarget = null;
        fightGoalActive = false;
        try {
            BaritoneAPI.getProvider().getPrimaryBaritone().getCustomGoalProcess().setGoal(null);
        } catch (Throwable ignored) {
        }
        InvUtils.swapBack();

        // Loop macht beim aktuellen Punkt weiter (laufen, angucken, abbauen).
        walking = true;
        goalSet = false;
        haveLastPos = false;
        lookTicks = 0;
        lookFinished = false;
        postLookWaitTicks = 0;
        announcedPoint = -1;
        mobCooldown = aborted ? 200 : 20;
        info("Kampf vorbei: wieder die vorige Hand, weiter mit Punkt %d.", currentPoint + 1);
    }

    private void lookAtEntity(LocalPlayer player, Entity target) {
        double dx = target.getX() - player.getX();
        double dy = target.getY() + target.getBbHeight() * 0.5 - player.getEyeY();
        double dz = target.getZ() - player.getZ();
        double horizontal = Math.sqrt(dx * dx + dz * dz);
        player.setYRot((float) Math.toDegrees(Math.atan2(dz, dx)) - 90.0f);
        player.setXRot((float) -Math.toDegrees(Math.atan2(dy, Math.max(horizontal, 1.0E-4))));
    }

    // ---- Mob-Liste ----

    /** Kennung einer Interaction: Größe, bei benannten Entities mit Name davor. */
    private String signature(Entity entity) {
        String size = String.format(Locale.ROOT, "%.2f x %.2f", entity.getBbWidth(), entity.getBbHeight());
        if (entity.hasCustomName() && entity.getCustomName() != null) {
            return entity.getCustomName().getString() + " | " + size;
        }
        return size;
    }

    public void toggleMobType() {
        if (!(mc.hitResult instanceof EntityHitResult hit)) {
            info("Du siehst keinen Mob an.");
            return;
        }

        Entity entity = hit.getEntity();
        if (!(entity instanceof Interaction)) {
            info("Das ist keine Interaction (%s). Für normale Mobs gilt hostile-only.", entity.getType().toString());
            return;
        }

        String sig = signature(entity);
        List<String> list = mobTypes.get();
        if (list.remove(sig)) {
            info("Aus der Mob-Liste entfernt: %s", sig);
        } else {
            list.add(sig);
            info("Zur Mob-Liste hinzugefügt: %s", sig);
        }
        mobTypes.onChanged();
    }

    public void listMobTypes() {
        if (mc.level == null || mc.player == null) return;

        Map<String, Integer> counts = new TreeMap<>();
        for (Entity entity : mc.level.entitiesForRendering()) {
            if (!(entity instanceof Interaction) || entity.distanceToSqr(mc.player) > 48.0 * 48.0) continue;
            counts.merge(signature(entity), 1, Integer::sum);
        }

        if (counts.isEmpty()) {
            info("Keine Interaction-Entities in 48 Blöcken.");
            return;
        }
        info("Interaction-Arten in der Nähe (Kennung, Anzahl):");
        for (Map.Entry<String, Integer> entry : counts.entrySet()) {
            info("  \"%s\" x%d%s", entry.getKey(), entry.getValue(),
                mobTypes.get().contains(entry.getKey()) ? "  [in Liste]" : "");
        }
    }

    // ---- Rotation ----

    private void smoothLookAt(BlockPos pos, LocalPlayer player) {
        rotateYawPitch(yawTo(pos, player), pitchTo(pos, player), player);
    }

    private float yawTo(BlockPos pos, LocalPlayer player) {
        double dx = pos.getX() + 0.5 - player.getX();
        double dz = pos.getZ() + 0.5 - player.getZ();
        return (float) Math.toDegrees(Math.atan2(dz, dx)) - 90.0f;
    }

    private float pitchTo(BlockPos pos, LocalPlayer player) {
        double dx = pos.getX() + 0.5 - player.getX();
        double dy = pos.getY() + 0.5 - player.getEyeY();
        double dz = pos.getZ() + 0.5 - player.getZ();
        double horizontal = Math.sqrt(dx * dx + dz * dz);
        return (float) -Math.toDegrees(Math.atan2(dy, Math.max(horizontal, 1.0E-4)));
    }

    private float smoothStep(float delta) {
        float step = delta * rotationSmoothing.get().floatValue();
        float max = Math.max(0.01f, rotationSpeed.get().floatValue());
        if (Math.abs(step) > max) step = Math.copySign(max, step);
        if (Math.abs(delta) > 0.05f && Math.abs(step) < 0.05f) step = Math.copySign(0.05f, delta);
        return step;
    }

    private void rotateYaw(float targetYaw, LocalPlayer player) {
        float yaw = player.getYRot();
        player.setYRot(yaw + smoothStep(wrap(targetYaw - yaw)));
    }

    private void rotateYawPitch(float targetYaw, float targetPitch, LocalPlayer player) {
        rotateYaw(targetYaw, player);
        float pitch = player.getXRot();
        float newPitch = pitch + smoothStep(targetPitch - pitch);
        player.setXRot(Math.max(-90.0f, Math.min(90.0f, newPitch)));
    }

    private float wrap(float angle) {
        return Mth.wrapDegrees(angle);
    }

    // ---- Punkte speichern / laden ----

    public void saveWalkPoint() {
        if (mc.player == null) return;
        syncActiveCategory();
        BlockPos pos = mc.player.blockPosition();

        List<PathPoint> list = categories.get(activeCategory);
        list.add(new PathPoint(pos, pos));
        writeCategory(activeCategory);
        info("Laufen + Stehen gespeichert: Kategorie %d (%s) -> %s. Punkt %d.",
            activeCategory + 1, categoryNames[activeCategory].get(), pos.toShortString(), list.size());
    }

    public void saveLookPoint() {
        syncActiveCategory();
        HitResult hit = mc.hitResult;
        if (!(hit instanceof BlockHitResult blockHit)) {
            info("Kein Block angesehen.");
            return;
        }

        List<PathPoint> list = categories.get(activeCategory);
        if (list.isEmpty()) {
            info("Bitte zuerst einen Laufen + Stehen Punkt speichern.");
            return;
        }

        PathPoint last = null;
        for (int i = list.size() - 1; i >= 0; i--) {
            if (!list.get(i).camera) {
                last = list.get(i);
                break;
            }
        }
        if (last == null) {
            info("Bitte zuerst einen Laufen + Stehen Punkt speichern.");
            return;
        }
        last.look = blockHit.getBlockPos().immutable();
        writeCategory(activeCategory);
        info("Angucken gespeichert: Kategorie %d (%s) -> %s für Punkt %d.",
            activeCategory + 1, categoryNames[activeCategory].get(), last.look.toShortString(), list.size());
    }

    private void writeCategory(int index) {
        List<String> stored = savedPoints[index].get();
        stored.clear();
        writingSetting = true;
        for (PathPoint point : categories.get(index)) stored.add(encode(point));
        savedPoints[index].onChanged();
        writingSetting = false;
    }

    private String encode(PathPoint point) {
        if (point.camera) {
            return String.format(Locale.ROOT, "Kamera Still: Yaw %.1f, Pitch %.1f", point.camYaw, point.camPitch);
        }
        return "Laufen + Stehen: " + point.walk.toShortString() + " | Angucken: " + point.look.toShortString();
    }

    private PathPoint decode(String text) {
        if (text == null) return null;

        String trimmed = text.trim();
        if (trimmed.toLowerCase().startsWith("kamera")) {
            float[] angles = parseAngles(trimmed);
            return angles == null ? null : new PathPoint(angles[0], angles[1]);
        }

        String[] parts = text.split("\\|");

        if (parts.length == 1) {
            BlockPos pos = parsePos(parts[0]);
            return pos == null ? null : new PathPoint(pos, pos);
        }

        String walkPart = parts[0];
        String lookPart = parts[1];
        int i = walkPart.indexOf(':');
        int j = lookPart.indexOf(':');
        if (i >= 0) walkPart = walkPart.substring(i + 1);
        if (j >= 0) lookPart = lookPart.substring(j + 1);

        BlockPos walk = parsePos(walkPart);
        BlockPos look = parsePos(lookPart);
        if (walk == null) return null;
        if (look == null) look = walk;
        return new PathPoint(walk, look);
    }

    private float[] parseAngles(String text) {
        Matcher matcher = Pattern.compile("-?\\d+(?:\\.\\d+)?").matcher(text);
        float[] values = new float[2];
        int found = 0;
        while (found < 2 && matcher.find()) {
            try {
                values[found++] = Float.parseFloat(matcher.group());
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return found == 2 ? values : null;
    }

    private BlockPos parsePos(String text) {
        String[] parts = text.trim().replace(" ", "").split(",");
        if (parts.length < 3) return null;
        try {
            return new BlockPos(Integer.parseInt(parts[0]), Integer.parseInt(parts[1]), Integer.parseInt(parts[2]));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private void syncActiveCategory() {
        int selected = selectedCategory.get();
        int index = Math.max(1, Math.min(CATEGORY_COUNT, selected)) - 1;

        if (index != activeCategory) {
            activeCategory = index;
            loadCategory(activeCategory);
            resetTraversal();
            info("Aktive Kategorie: %d (%s).", activeCategory + 1, categoryNames[activeCategory].get());
        } else if (categories.get(activeCategory).isEmpty() && !savedPoints[activeCategory].get().isEmpty()) {
            loadCategory(activeCategory);
        }
    }

    private void loadCategory(int index) {
        List<PathPoint> list = categories.get(index);
        list.clear();
        for (String text : savedPoints[index].get()) {
            PathPoint point = decode(text);
            if (point != null) list.add(point);
        }
    }

    private void resetTraversal() {
        currentPoint = 0;
        walking = true;
        goalSet = false;
        lookTicks = 0;
        postLookWaitTicks = 0;
        lookFinished = false;
        announcedPoint = -1;
        haveLastPos = false;
        initialCenterPending = true;
        holdingCamera = false;
        holdTargetSet = false;
        descentFreeze = false;
        postDescentDistance = 0.0;
    }

    // ---- Steuerung (auch vom Command genutzt) ----

    public void toggleLoop() {
        syncActiveCategory();
        if (running) {
            stopLoop();
            info("Block Loop gestoppt.");
            return;
        }
        if (categories.get(activeCategory).isEmpty()) {
            info("Kategorie %d ist leer.", activeCategory + 1);
            return;
        }
        resetTraversal();
        applyBaritoneFreeLook();
        running = true;
        info("Block Loop gestartet: Kategorie %d (%s), %d Punkte.",
            activeCategory + 1, categoryNames[activeCategory].get(), categories.get(activeCategory).size());
    }

    private void applyBaritoneFreeLook() {
        try {
            BaritoneAPI.getSettings().freeLook.value = baritoneFreeLook.get();
        } catch (Throwable ignored) {
        }
    }

    public void addCameraHold() {
        LocalPlayer player = mc.player;
        if (player == null) return;

        syncActiveCategory();
        float yaw = wrap(player.getYRot());
        float pitch = player.getXRot();

        List<PathPoint> list = categories.get(activeCategory);
        list.add(new PathPoint(yaw, pitch));
        writeCategory(activeCategory);
        info("Kamera Still gespeichert: Kategorie %d (%s) -> Yaw %.1f, Pitch %.1f. Eintrag %d.",
            activeCategory + 1, categoryNames[activeCategory].get(), yaw, pitch, list.size());
    }

    public void startLoop() {
        if (!running) toggleLoop();
    }

    public void stopLoop() {
        try {
            if (goalSet) BaritoneAPI.getProvider().getPrimaryBaritone().getCustomGoalProcess().setGoal(null);
        } catch (Throwable ignored) {
        }
        if (fighting) {
            fighting = false;
            fightTarget = null;
            try {
                InvUtils.swapBack();
            } catch (Throwable ignored) {
            }
        }
        running = false;
        goalSet = false;
        walking = true;
        holdingCamera = false;
        holdTargetSet = false;
        lookTicks = 0;
        if (mc.options != null) mc.options.keyAttack.setDown(false);
    }

    public void clearBlocks() {
        syncActiveCategory();
        List<PathPoint> list = categories.get(activeCategory);
        int removed = list.size();
        list.clear();
        savedPoints[activeCategory].reset();
        if (running) stopLoop();
        info("Kategorie %d (%s) zurückgesetzt. %d Punkte gelöscht.",
            activeCategory + 1, categoryNames[activeCategory].get(), removed);
    }

    public void selectTarget() {
        saveWalkPoint();
    }

    public List<BlockPos> getBlocks() {
        syncActiveCategory();
        List<BlockPos> result = new ArrayList<>();
        for (PathPoint point : categories.get(activeCategory)) {
            if (!point.camera) result.add(point.walk);
        }
        return result;
    }

    private int getLookWaitTicks() {
        return (int) Math.round(lookWaitSeconds[activeCategory].get() * 20.0);
    }

    // ---- Klicks ----

    private void tickRightClick(PathPoint point, LocalPlayer player) {
        mc.options.keyUse.setDown(rightClickHold.get());

        if (autoBreak.get()) {
            // Direkt abbauen, ohne Taste und ohne Fadenkreuz: läuft auch bei offenem Menü.
            mc.options.keyAttack.setDown(false);
            if (mc.gameMode != null && mc.level != null
                && mc.gameMode.continueDestroyBlock(point.look, Direction.DOWN)) {
                player.swing(InteractionHand.MAIN_HAND);
            }
        } else {
            // Altes Verhalten: Angriffstaste halten (wirkt nur ohne offenes Menü).
            mc.options.keyAttack.setDown(true);
            if (mc.gameMode != null) mc.gameMode.continueDestroyBlock(point.look, Direction.DOWN);
        }
    }

    private void releaseRightClick() {
        if (mc.options != null) mc.options.keyUse.setDown(false);
    }
}
