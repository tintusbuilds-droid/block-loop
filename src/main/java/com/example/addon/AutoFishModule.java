package com.example.addon;

import meteordevelopment.meteorclient.events.packets.PacketEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.DoubleSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;

import java.lang.reflect.Field;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static meteordevelopment.meteorclient.MeteorClient.mc;

/**
 * Spielt das Angel-Minispiel automatisch: Der Server schickt Fisch- und Zonenposition als Farbwerte
 * in einer Bossbar (Schriftarten fishing:a bis fishing:f). Wir lesen sie aus und halten bzw. lassen
 * Rechtsklick los, damit die Zone beim Fisch bleibt. Nach dem Fang wirft er die Angel automatisch neu aus.
 */
public class AutoFishModule extends Module {
    // Beispiel: color=#0303F6,shadowColor=0,font=Resource[id=fishing:c]
    private static final Pattern PART =
        Pattern.compile("color=#([0-9A-Fa-f]{6}),shadowColor=-?\\d+,font=Resource\\[id=fishing:(\\w)\\]");

    private static final class Snapshot {
        final int zonePrev, zoneCur, fishPrev, fishCur, progress;
        final boolean inZone;
        final long tick;

        Snapshot(int zonePrev, int zoneCur, int fishPrev, int fishCur, int progress, boolean inZone, long tick) {
            this.zonePrev = zonePrev;
            this.zoneCur = zoneCur;
            this.fishPrev = fishPrev;
            this.fishCur = fishCur;
            this.progress = progress;
            this.inZone = inZone;
            this.tick = tick;
        }
    }

    private final SettingGroup sg = settings.getDefaultGroup();

    private final Setting<Double> leadTicks = sg.add(new DoubleSetting.Builder()
        .name("lead-ticks")
        .description("Wie viele Ticks die Fischbewegung vorausgerechnet wird.")
        .defaultValue(3.0)
        .min(0.0)
        .max(10.0)
        .sliderRange(0.0, 10.0)
        .build());

    private final Setting<Double> deadband = sg.add(new DoubleSetting.Builder()
        .name("deadband")
        .description("Toleranz in Einheiten (0-255), bevor die Taste gewechselt wird.")
        .defaultValue(4.0)
        .min(0.0)
        .max(30.0)
        .sliderRange(0.0, 30.0)
        .build());

    private final Setting<Double> targetOffset = sg.add(new DoubleSetting.Builder()
        .name("target-offset")
        .description("Verschiebt das Ziel relativ zum Fisch (positiv = höher). Nur zum Feintunen.")
        .defaultValue(0.0)
        .min(-30.0)
        .max(30.0)
        .sliderRange(-30.0, 30.0)
        .build());

    private final Setting<Boolean> autoCast = sg.add(new BoolSetting.Builder()
        .name("auto-cast")
        .description("Nach dem Fang die Angel automatisch neu auswerfen (ein Rechtsklick).")
        .defaultValue(true)
        .build());

    private final Setting<Double> castDelay = sg.add(new DoubleSetting.Builder()
        .name("cast-delay")
        .description("Wartezeit in Sekunden zwischen Fang und neuem Auswerfen.")
        .defaultValue(1.0)
        .min(0.3)
        .max(5.0)
        .sliderRange(0.3, 5.0)
        .build());

    private final Setting<Double> biteTimeout = sg.add(new DoubleSetting.Builder()
        .name("bite-timeout")
        .description("Kommt so lange kein Biss (Sekunden), wird die Angel eingeholt und neu ausgeworfen. 0 = aus.")
        .defaultValue(60.0)
        .min(0.0)
        .max(300.0)
        .sliderRange(0.0, 300.0)
        .build());

    private final Setting<Boolean> chatInfo = sg.add(new BoolSetting.Builder()
        .name("chat-info")
        .description("Gibt jede Sekunde Zone, Fisch und Fortschritt im Chat aus (zum Testen).")
        .defaultValue(false)
        .build());

    private volatile Snapshot state;
    private volatile UUID activeBar;
    private volatile long tick;
    private volatile int bobberId = -1;
    private volatile long bobberTick = -1000;
    private volatile long lastClickTick = -1000;
    private boolean holding;

    private boolean gameWasActive;
    private boolean casting;
    private boolean pendingRelease;
    private int castRetries;
    private int clickTicksLeft;
    private int staleBobberId = -1;
    private long nextCastTick;

    public AutoFishModule() {
        super(AddonTemplate.FISH_CATEGORY, "auto-fish",
            "Spielt das Angel-Minispiel automatisch (Angel muss in der Hand sein, kein Menü offen).");
    }

    @Override
    public void onActivate() {
        state = null;
        activeBar = null;
        tick = 0;
        holding = false;
        gameWasActive = false;
        casting = false;
        pendingRelease = false;
        clickTicksLeft = 0;
        castRetries = 0;
        bobberId = -1;
        staleBobberId = -1;
    }

    @Override
    public void onDeactivate() {
        releaseKey();
        state = null;
        activeBar = null;
    }

    // ---- Daten vom Server lesen (Netzwerk-Thread) ----

    @EventHandler
    private void onPacket(PacketEvent.Receive event) {
        Packet<?> packet = event.packet;
        String className = packet.getClass().getSimpleName();

        if (className.equals("ClientboundAddEntityPacket")) {
            checkBobber(packet);
            return;
        }
        if (!className.contains("BossEvent")) return;

        try {
            Object idValue = readField(packet, "id");
            Object operation = readField(packet, "operation");
            if (!(idValue instanceof UUID id) || operation == null) return;

            Component name = findComponent(operation);
            if (name == null) return;

            Snapshot snapshot = parse(name.toString());
            if (snapshot != null) {
                activeBar = id;
                state = snapshot;
            } else if (id.equals(activeBar)) {
                // Der Name der Minispiel-Bossbar ist leer/geändert: Minispiel beendet.
                activeBar = null;
                state = null;
            }
        } catch (Throwable ignored) {
        }
    }

    /** Merkt sich den eigenen Angelhaken (Besitzer = wir, oder kurz nach unserem Klick in der Nähe). */
    private void checkBobber(Packet<?> packet) {
        try {
            Object type = readField(packet, "type");
            if (type == null || !String.valueOf(type).contains("fishing_bobber")) return;
            Object idValue = readField(packet, "id");
            if (!(idValue instanceof Integer id) || mc.player == null) return;

            Object data = readField(packet, "data");
            boolean own = data instanceof Integer owner && owner == mc.player.getId();

            if (!own && tick - lastClickTick <= 60) {
                Object x = readField(packet, "x");
                Object y = readField(packet, "y");
                Object z = readField(packet, "z");
                if (x instanceof Double dx && y instanceof Double dy && z instanceof Double dz) {
                    double ox = dx - mc.player.getX();
                    double oy = dy - mc.player.getY();
                    double oz = dz - mc.player.getZ();
                    own = ox * ox + oy * oy + oz * oz < 100.0;
                }
            }

            if (own) {
                bobberId = id;
                bobberTick = tick;
            }
        } catch (Throwable ignored) {
        }
    }

    private boolean bobberOut() {
        int id = bobberId;
        if (id < 0 || mc.level == null) return false;
        if (tick - bobberTick < 10) return true;
        return mc.level.getEntity(id) != null;
    }

    private void click() {
        clickTicksLeft = 3;
        lastClickTick = tick;
    }

    private Snapshot parse(String text) {
        if (!text.contains("fishing:")) return null;

        int[] rgb = new int[128];
        boolean[] present = new boolean[128];
        Matcher matcher = PART.matcher(text);
        while (matcher.find()) {
            char font = matcher.group(2).charAt(0);
            if (font >= 128) continue;
            rgb[font] = Integer.parseInt(matcher.group(1), 16);
            present[font] = true;
        }

        boolean fishOutside = present['e'];
        boolean fishInside = present['f'];
        if (!present['c'] || !(fishOutside || fishInside)) return null;

        int zone = rgb['c'];
        int fish = fishOutside ? rgb['e'] : rgb['f'];
        int progress = present['d'] ? (rgb['d'] >> 16) & 255 : 0;

        // R = Wert des vorigen Ticks, G = aktueller Wert.
        return new Snapshot((zone >> 16) & 255, (zone >> 8) & 255,
            (fish >> 16) & 255, (fish >> 8) & 255, progress, fishInside, tick);
    }

    private static Object readField(Object target, String name) throws Exception {
        for (Class<?> c = target.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Field field = c.getDeclaredField(name);
                field.setAccessible(true);
                return field.get(target);
            } catch (NoSuchFieldException ignored) {
            }
        }
        return null;
    }

    private static Component findComponent(Object target) throws Exception {
        for (Class<?> c = target.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field field : c.getDeclaredFields()) {
                field.setAccessible(true);
                Object value = field.get(target);
                if (value instanceof Component component) return component;
            }
        }
        return null;
    }

    // ---- Steuerung (Client-Tick) ----

    @EventHandler
    private void onTickPre(TickEvent.Pre event) {
        tick++;
        if (mc.player == null || mc.options == null) return;

        Snapshot s = state;
        boolean playing = s != null && tick - s.tick <= 10;

        if (playing) {
            gameWasActive = true;
            clickTicksLeft = 0;
            pendingRelease = false;
            play(s);
            return;
        }

        if (gameWasActive) {
            // Minispiel gerade beendet (Fang oder verloren).
            gameWasActive = false;
            releaseKey();
            if (autoCast.get()) {
                casting = true;
                castRetries = 0;
                staleBobberId = bobberId;
                nextCastTick = tick + Math.round(castDelay.get() * 20.0);
            }
            return;
        }

        // Einzelner Klick (3 Ticks gedrückt, dann loslassen).
        if (clickTicksLeft > 0) {
            mc.options.keyUse.setDown(true);
            if (--clickTicksLeft == 0) pendingRelease = true;
            return;
        }
        if (pendingRelease) {
            mc.options.keyUse.setDown(false);
            pendingRelease = false;
        }
        if (holding) releaseKey();

        if (!autoCast.get()) return;

        if (casting) {
            // Fertig, sobald ein NEUER Haken von uns im Wasser ist.
            if (bobberId != staleBobberId && bobberOut()) {
                casting = false;
                castRetries = 0;
                info("Angel ausgeworfen, warte auf Biss.");
                return;
            }
            if (tick >= nextCastTick) {
                if (castRetries >= 3) {
                    info("Auswerfen klappt nicht (3 Versuche). Auto-Cast pausiert, wirf bitte selbst aus.");
                    casting = false;
                    return;
                }
                castRetries++;
                click();
                nextCastTick = tick + 50;
            }
            return;
        }

        // Wartet auf den Biss: bei Zeitüberschreitung einholen und neu auswerfen.
        double timeout = biteTimeout.get();
        if (timeout > 0 && bobberOut() && tick - bobberTick > timeout * 20.0) {
            info("Kein Biss seit %.0f s -> Angel wird eingeholt und neu ausgeworfen.", timeout);
            click();
            casting = true;
            castRetries = 0;
            staleBobberId = bobberId;
            nextCastTick = tick + Math.round(castDelay.get() * 20.0) + 20;
        }
    }

    private void play(Snapshot s) {
        double zone = s.zoneCur;
        double velocity = s.zoneCur - s.zonePrev;
        double fishVelocity = s.fishCur - s.fishPrev;

        double target = s.fishCur + fishVelocity * leadTicks.get() + targetOffset.get();
        // Wo kommt die Zone zum Stehen, wenn wir jetzt loslassen? (Beim Steigen bremst sie um 1 pro Tick.)
        double predicted = velocity > 0 ? zone + velocity * (velocity + 1) / 2.0 : zone + velocity;

        boolean hold = predicted < target - deadband.get();
        mc.options.keyUse.setDown(hold);
        holding = hold;

        if (chatInfo.get() && tick % 20 == 0) {
            info("Zone %d, Fisch %d (%s), Fortschritt %d/255, %s",
                s.zoneCur, s.fishCur, s.inZone ? "in Zone" : "außerhalb", s.progress, hold ? "halten" : "loslassen");
        }
    }

    private void releaseKey() {
        if (mc.options != null) mc.options.keyUse.setDown(false);
        holding = false;
    }
}
