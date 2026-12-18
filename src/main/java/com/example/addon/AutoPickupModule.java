package com.example.addon;

import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.DoubleSetting;
import meteordevelopment.meteorclient.settings.KeybindSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.settings.StringListSetting;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.utils.misc.Keybind;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;

import static meteordevelopment.meteorclient.MeteorClient.mc;

/**
 * Führt in festen Abständen eine einstellbare Schrittliste aus (Homes anteleportieren, Arbeiter anklicken,
 * Menüeinträge anklicken). Zwischen den Durchläufen läuft ein Countdown mit zufälligem Versatz.
 *
 * Schritte (eine pro Zeile):
 *   /home 1          Befehl senden
 *   wait 3           3 Sekunden warten
 *   use              einmal Rechtsklick auf das, was du ansiehst
 *   click Text       Menüeintrag anklicken, dessen Name "Text" enthält
 *   close            Menü schließen
 *   # Text           Kommentar (wird übersprungen)
 */
public class AutoPickupModule extends Module {
    private final SettingGroup sgSteps = settings.getDefaultGroup();
    private final SettingGroup sgTime = settings.createGroup("Countdown");

    private final Setting<List<String>> steps;
    private final Setting<Double> stepDelay;
    private final Setting<Double> clickTimeout;
    private final Setting<Boolean> chatInfo;
    private final Setting<Keybind> runNowKey;

    private final Setting<Double> minMinutes;
    private final Setting<Double> maxMinutes;
    private final Setting<Double> offsetMinutes;
    private final Setting<Boolean> runOnStart;

    private long tick;
    private long nextRunTick;
    private boolean running;
    private List<String> queue = new ArrayList<>();
    private int index;
    private long waitUntil;
    private long stepFirstTick = -1;
    private int clickTicksLeft;
    private boolean pendingRelease;

    public AutoPickupModule() {
        super(AddonTemplate.PICKUP_CATEGORY, "auto-pickup",
            "Führt in festen Abständen eine Schrittliste aus (Homes, Arbeiter anklicken, einsammeln).");

        List<String> defaults = new ArrayList<>(List.of(
            "/home 1", "wait 3", "use", "wait 1.5", "click Alles einsammeln", "wait 0.7",
            "click Job einsammeln", "wait 0.7", "close", "wait 1",
            "/home 2", "wait 3", "use", "wait 1.5", "click Alles einsammeln", "wait 0.7",
            "click Job einsammeln", "wait 0.7", "close", "wait 1",
            "/home 3", "wait 3", "use", "wait 1.5", "click Alles einsammeln", "wait 0.7",
            "click Job einsammeln", "wait 0.7", "close"
        ));

        steps = sgSteps.add(new StringListSetting.Builder()
            .name("steps")
            .description("Schritte der Reihe nach: /befehl, wait Sekunden, use, click Menüname, close.")
            .defaultValue(defaults)
            .build());

        stepDelay = sgSteps.add(new DoubleSetting.Builder()
            .name("step-delay")
            .description("Pause in Sekunden nach jedem Befehl, Klick und close (zusätzlich zu wait).")
            .defaultValue(0.5)
            .min(0.0)
            .max(10.0)
            .sliderRange(0.0, 5.0)
            .build());

        clickTimeout = sgSteps.add(new DoubleSetting.Builder()
            .name("click-timeout")
            .description("So lange wartet ein click-Schritt auf das Menü bzw. den Eintrag (Sekunden), sonst wird er übersprungen.")
            .defaultValue(5.0)
            .min(0.5)
            .max(30.0)
            .sliderRange(0.5, 15.0)
            .build());

        chatInfo = sgSteps.add(new BoolSetting.Builder()
            .name("chat-info")
            .description("Zeigt Schritte und Countdown im Chat an.")
            .defaultValue(true)
            .build());

        runNowKey = sgSteps.add(new KeybindSetting.Builder()
            .name("run-now")
            .description("Startet sofort einen Durchlauf (zum Testen).")
            .defaultValue(Keybind.none())
            .action(this::startRun)
            .build());

        minMinutes = sgTime.add(new DoubleSetting.Builder()
            .name("min-minutes")
            .description("Kürzeste Wartezeit zwischen zwei Durchläufen (Minuten).")
            .defaultValue(9.0)
            .min(0.1)
            .max(120.0)
            .sliderRange(1.0, 30.0)
            .build());

        maxMinutes = sgTime.add(new DoubleSetting.Builder()
            .name("max-minutes")
            .description("Längste Wartezeit ohne Versatz (Minuten).")
            .defaultValue(10.0)
            .min(0.1)
            .max(120.0)
            .sliderRange(1.0, 30.0)
            .build());

        offsetMinutes = sgTime.add(new DoubleSetting.Builder()
            .name("random-offset")
            .description("Zusätzlicher zufälliger Versatz von 0 bis X Minuten pro Countdown.")
            .defaultValue(3.0)
            .min(0.0)
            .max(30.0)
            .sliderRange(0.0, 10.0)
            .build());

        runOnStart = sgTime.add(new BoolSetting.Builder()
            .name("run-on-start")
            .description("Beim Einschalten sofort einen Durchlauf starten, danach läuft der Countdown.")
            .defaultValue(true)
            .build());
    }

    @Override
    public void onActivate() {
        tick = 0;
        running = false;
        index = 0;
        stepFirstTick = -1;
        clickTicksLeft = 0;
        pendingRelease = false;

        if (runOnStart.get()) nextRunTick = 20;
        else scheduleNext();
    }

    @Override
    public void onDeactivate() {
        running = false;
        clickTicksLeft = 0;
        pendingRelease = false;
        if (mc.options != null) mc.options.keyUse.setDown(false);
    }

    // ---- Ablauf ----

    @EventHandler
    private void onTick(TickEvent.Post event) {
        tick++;
        if (mc.player == null || mc.level == null || mc.options == null) return;

        // Einzelklick: 3 Ticks gedrückt, dann loslassen.
        if (clickTicksLeft > 0) {
            mc.options.keyUse.setDown(true);
            if (--clickTicksLeft == 0) pendingRelease = true;
        } else if (pendingRelease) {
            mc.options.keyUse.setDown(false);
            pendingRelease = false;
        }

        if (!running) {
            if (tick >= nextRunTick) startRun();
            return;
        }

        if (tick < waitUntil || clickTicksLeft > 0) return;

        if (index >= queue.size()) {
            finishRun();
            return;
        }

        boolean advance = execute(queue.get(index).trim());
        if (advance) {
            index++;
            stepFirstTick = -1;
        }
    }

    public void startRun() {
        if (running || mc.player == null) return;
        queue = new ArrayList<>(steps.get());
        index = 0;
        stepFirstTick = -1;
        waitUntil = tick;
        running = true;
        if (chatInfo.get()) info("Durchlauf gestartet (%d Schritte).", queue.size());
    }

    private void finishRun() {
        running = false;
        scheduleNext();
    }

    private void scheduleNext() {
        double min = Math.min(minMinutes.get(), maxMinutes.get());
        double max = Math.max(minMinutes.get(), maxMinutes.get());
        ThreadLocalRandom random = ThreadLocalRandom.current();

        double minutes = min + random.nextDouble() * (max - min) + random.nextDouble() * offsetMinutes.get();
        long seconds = Math.round(minutes * 60.0);
        nextRunTick = tick + seconds * 20;
        if (chatInfo.get()) info("Nächster Durchlauf in %d:%02d Minuten.", seconds / 60, seconds % 60);
    }

    /** Führt einen Schritt aus. true = weiter zum nächsten Schritt, false = diesen Schritt noch einmal versuchen. */
    private boolean execute(String line) {
        if (line.isEmpty() || line.startsWith("#")) return true;

        String lower = line.toLowerCase(Locale.ROOT);
        long delay = Math.round(stepDelay.get() * 20.0);

        if (line.startsWith("/")) {
            if (chatInfo.get()) info("Befehl: %s", line);
            mc.player.connection.sendCommand(line.substring(1));
            waitUntil = tick + delay;
            return true;
        }

        if (lower.startsWith("wait")) {
            String number = line.substring(4).replace(":", "").replace(',', '.').trim();
            try {
                waitUntil = tick + Math.round(Double.parseDouble(number) * 20.0);
            } catch (NumberFormatException e) {
                info("Ungültige Wartezeit: %s", line);
            }
            return true;
        }

        if (lower.equals("use")) {
            if (chatInfo.get()) info("Rechtsklick.");
            clickTicksLeft = 3;
            waitUntil = tick + delay;
            return true;
        }

        if (lower.equals("close")) {
            mc.player.closeContainer();
            waitUntil = tick + delay;
            return true;
        }

        if (lower.startsWith("click")) {
            String needle = line.substring(5).trim();
            if (needle.startsWith(":")) needle = needle.substring(1).trim();
            return clickByName(needle.toLowerCase(Locale.ROOT), delay);
        }

        info("Unbekannter Schritt: %s", line);
        return true;
    }

    /** Klickt im offenen Menü den Eintrag, dessen Name den Text enthält. Wartet, bis Menü und Eintrag da sind. */
    private boolean clickByName(String needle, long delay) {
        if (stepFirstTick < 0) stepFirstTick = tick;

        boolean open = mc.player.containerMenu != mc.player.inventoryMenu;
        if (open && mc.gameMode != null && !needle.isEmpty()) {
            AbstractContainerMenu menu = mc.player.containerMenu;
            for (Slot slot : menu.slots) {
                ItemStack stack = slot.getItem();
                if (stack.isEmpty()) continue;

                String name = stack.getHoverName().getString().toLowerCase(Locale.ROOT);
                if (name.contains(needle)) {
                    mc.gameMode.handleContainerInput(menu.containerId, slot.index, 0, ContainerInput.PICKUP, mc.player);
                    if (chatInfo.get()) info("Geklickt: %s (Slot %d).", needle, slot.index);
                    waitUntil = tick + delay;
                    return true;
                }
            }
        }

        if (tick - stepFirstTick > Math.round(clickTimeout.get() * 20.0)) {
            info("Nicht gefunden: \"%s\" -> Schritt übersprungen.", needle);
            return true;
        }
        return false;
    }
}
