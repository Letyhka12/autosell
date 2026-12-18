package ru.autosell;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.world.Container;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.item.alchemy.PotionContents;
import net.minecraft.client.gui.screens.ChatScreen;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.client.gui.screens.DisconnectedScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.item.ItemStack;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import java.util.concurrent.ThreadLocalRandom;

import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.literal;

public class AutoSell implements ClientModInitializer {
    // настройки
    private static final int SALES = 5;        // сколько лотов выставлять
    private static final int KEEP = 5;         // осталось столько стаков или меньше: идём к сундуку
    private static final int AWAY_WAIT = 40;   // секунд сидеть на другой анке
    private static final int AFTER_JOIN = 10;  // секунд после захода до /ah
    private static final int BUTTON_SLOT = 46; // кнопка в окне /ah
    private static final int CLICKS = 5;       // сколько лотов снимать
    private static final int CLICK_WAIT = 10; // тиков между кликами по инвентарю (10 = полсекунды)
    private static final int SECOND = 20;      // тиков в секунде
    private static final int LETTER = 2;       // тиков на одну букву

    private interface Action { boolean run(Minecraft mc); }           // false = остановиться
    private record Step(Action action, int ticks, boolean inMenu) { }

    private final List<Step> steps = new ArrayList<>();
    private boolean active;
    private boolean loop;
    private int index;
    private int timer;
    private int relistStart; // шаг, с которого начинается снятие лотов
    private int ahTries;     // сколько раз повторяли /ah
    private int sellStart;   // шаг, с которого начинаются продажи
    private int awayNumber;  // какая анка из списка следующая
    private boolean refill;  // пора ли идти к сундуку
    private String sellServer; // анка, где сейчас продаём (null = ещё не выбрана)
    private boolean openGui;
    private boolean autostart = true; // запускаться самому после захода на сервер
    private boolean justJoined = true; // ещё не запускались после захода
    private int joinTicks;
    private static final int EMPTY_WAIT = 15 * 60; // сундук пуст: проверить снова через столько секунд
    private static final int RECONNECT_WAIT = 30; // секунд до переподключения
    private static final int RECONNECT_MAX = 5;   // попыток подряд
    private ServerData lastServer;
    private boolean reconnecting;
    private int reconnectTicks;
    private int reconnectTries;
    private int stableTicks;
    private String home = "216";      // анка, где стоит сундук
    private static final int ROWS = 6; // сколько разных предметов можно продавать
    // предмет и цена от/до, меняются в /autosell gui
    private final String[] itemNames = {"опыт", "", "", "", "", ""};
    private final int[] priceMin = {145000, 0, 0, 0, 0, 0};
    private final int[] priceMax = {149999, 0, 0, 0, 0, 0};
    private final int[] amount = new int[ROWS]; // по сколько штук продавать, 0 = весь стак
    private int price;            // цена текущего лота
    private int priceFloor;       // ниже этой цены не опускаемся
    private int delayMin = 3;      // пауза между продажами, секунды (меняется в /autosell gui)
    private int delayMax = 10;
    private int lastPause;
    private int confirmTries;
    private boolean sellRest;     // продаём остатки меньше нужной пачки
    private boolean tooExpensive; // сервер ответил "слишком дорого"
    private String command = "";      // команда продажи для предмета в руке
    private String away = "";         // анки для ухода через запятую, пусто = /hub

    @Override
    public void onInitializeClient() {
        loadConfig();
        ClientReceiveMessageEvents.GAME.register((message, overlay) -> {
            String text = message.getString().replaceAll("§.", "").toLowerCase();
            if (text.contains("слишком дорого")) tooExpensive = true;
        });
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, access) -> dispatcher.register(
            literal("autosell")
                .executes(c -> start(true))
                .then(literal("gui").executes(c -> { openGui = true; return 1; }))
                .then(literal("once").executes(c -> start(false)))
                .then(literal("loop").executes(c -> start(true)))
                .then(literal("stop").executes(c -> { stop("остановлено"); return 1; }))));
        ClientTickEvents.END_CLIENT_TICK.register(this::tick);
    }

    private void buildScript() {
        steps.clear();
        add(mc -> true, 0, false);
        if (refill) {
            typeLine(() -> "/an" + home, random(AFTER_JOIN, AFTER_JOIN + 4));
            addChestSteps();
        }
        if (refill || sellServer == null) {
            sellServer = nextAway();
            typeLine(() -> "/" + sellServer, random(AFTER_JOIN, AFTER_JOIN + 4));
            refill = false;
        }
        sellStart = steps.size();
        for (int i = 0; i < SALES; i++) {
            add(this::equipBottle, 1, false);
                        // вся пауза 3-10 сек, из неё вычитаем взятие пузырька и набор текста
            int pause = nextPause()
                    - SECOND - 16 * LETTER;
            // после последней продажи сразу идём в /hub
            typeCommand(i == SALES - 1 ? SECOND : pause);
        }
        // хаб, возврат на анку продажи и снятие лотов
        relistStart = steps.size();
        typeLine(() -> "/hub", random(AWAY_WAIT - 5, AWAY_WAIT + 5));
        typeLine(() -> "/" + sellServer, random(AFTER_JOIN, AFTER_JOIN + 4));
        int ahStep = steps.size();
        typeLine(() -> "/ah", 2);
        // окно не открылось (рано после захода): пишем /ah ещё раз
        add(mc -> {
            if (mc.player.containerMenu != mc.player.inventoryMenu) {
                ahTries = 0;
            } else if (++ahTries < 30) {
                index = ahStep - 1;
            }
            return true; // после 30 попыток следующий шаг остановит мод
        }, 0, true);
        add(mc -> click(mc, BUTTON_SLOT), 5, true);
        for (int i = 0; i < CLICKS; i++) {
            add(mc -> click(mc, 0), 1, true);
        }
        add(mc -> { mc.player.closeContainer(); return true; }, 1, true);
        // лоты сняты, значит всё непроданное в инвентаре: пора ли к сундуку?
        // следующий круг идёт уже на другой анке из списка
        add(mc -> { refill = bottleStacks(mc) <= KEEP; sellServer = null; return true; }, 1, false);
    }

    private void add(Action action, int seconds, boolean inMenu) {
        steps.add(new Step(action, seconds * SECOND, inMenu));
    }

    // открывает чат, набирает команду по букве и отправляет
    private void typeCommand(int pause) {
        int longest = "/ah sell 2000000000".length();
        int typeStart = steps.size();
        for (int i = 1; i <= longest; i++) {
            int length = i;
            boolean first = i == 1;
            steps.add(new Step(mc -> {
                if (!first && !(mc.screen instanceof ChatScreen)) return chatClosed();
                mc.setScreen(new ChatScreen(command.substring(0, Math.min(length, command.length())), false));
                return true;
            }, LETTER, first ? false : true));
        }
        steps.add(new Step(mc -> {
            if (!(mc.screen instanceof ChatScreen)) return chatClosed();
            ItemStack held = mc.player.getMainHandItem();
            if (!ready(held)) {
                say("в руке не то количество, не продаю, остановлено");
                return false;
            }
            tooExpensive = false;
            // ещё раз сообщаем серверу, какой слот в руке (после смены анки он мог забыть)
            mc.player.connection.send(
                    new ServerboundSetCarriedItemPacket(mc.player.getInventory().getSelectedSlot()));
            mc.player.connection.sendCommand(command.substring(1));
            mc.setScreen(null);
            return true;
        }, 2 * SECOND, true)); // две секунды ждём ответ сервера
        steps.add(new Step(mc -> {
            if (!tooExpensive) {
                confirmTries = 0;
                return true;
            }
            // сервер просит подтвердить дорогую цену: вводим ту же команду ещё раз
            if (++confirmTries > 3) {
                say("сервер не принимает цену, остановлено");
                return false;
            }
            index = typeStart - 1;
            return true;
        }, Math.max(1, pause - 2 * SECOND), true));
    }

    // открывает чат, набирает любую команду по букве, отправляет и ждёт wait секунд
    private void typeLine(Supplier<String> line, int wait) {
        int max = 16;
        int sendIndex = steps.size() + max;
        for (int i = 1; i <= max; i++) {
            int length = i;
            boolean first = i == 1;
            steps.add(new Step(mc -> {
                String text = line.get();
                if (!first && !(mc.screen instanceof ChatScreen)) return chatClosed();
                if (length > text.length()) {
                    index = sendIndex - 1; // команда уже набрана целиком
                    return true;
                }
                mc.setScreen(new ChatScreen(text.substring(0, length), false));
                return true;
            }, LETTER, !first));
        }
        steps.add(new Step(mc -> {
            if (!(mc.screen instanceof ChatScreen)) return chatClosed();
            mc.player.connection.sendCommand(line.get().substring(1));
            mc.setScreen(null);
            return true;
        }, wait * SECOND, true));
    }

    // пауза между продажами: каждый раз отличается от предыдущей минимум на секунду
    private int nextPause() {
        int pause;
        int tries = 0;
        do {
            pause = random(delayMin * SECOND, delayMax * SECOND);
        } while (Math.abs(pause - lastPause) < SECOND && ++tries < 20);
        lastPause = pause;
        return pause;
    }

    private static int random(int min, int max) {
        return ThreadLocalRandom.current().nextInt(min, max + 1);
    }

    private boolean chatClosed() {
        say("чат закрыт, остановлено");
        return false;
    }

    // набирает из сундука предметы из списка, пока в инвентаре есть место
    private void addChestSteps() {
        steps.add(new Step(mc -> {
            if (mc.hitResult instanceof BlockHitResult hit && hit.getType() == HitResult.Type.BLOCK
                    && mc.level.getBlockEntity(hit.getBlockPos()) instanceof Container) {
                mc.gameMode.useItemOn(mc.player, InteractionHand.MAIN_HAND, hit);
                return true;
            }
            say("не вижу сундук, остановлено");
            return false;
        }, SECOND, false));
        int closeStep = steps.size() + 36; // шаг, который закрывает сундук
        for (int i = 0; i < 36; i++) {
            steps.add(new Step(mc -> {
                LocalPlayer player = mc.player;
                if (player.containerMenu == player.inventoryMenu) {
                    say("сундук не открылся, остановлено");
                    return false;
                }
                // инвентарь полон: сразу закрываем сундук
                if (freeSlots(player) <= 2) {
                    index = closeStep - 1;
                    return true;
                }
                // последние 36 слотов окна принадлежат игроку, остальные сундуку
                for (int slot = 0; slot < player.containerMenu.slots.size() - 36; slot++) {
                    if (rowOf(player.containerMenu.slots.get(slot).getItem()) < 0) continue;
                    mc.gameMode.handleInventoryMouseClick(
                            player.containerMenu.containerId, slot, 0, ClickType.QUICK_MOVE, player);
                    return true;
                }
                index = closeStep - 1; // в сундуке больше нет пузырьков
                return true;
            }, 10, true));
        }
        steps.add(new Step(mc -> {
            mc.player.closeContainer();
            if (bottleStacks(mc) > 0) return true;
            // сундук пуст: уходим в хаб, через 15 минут проверяем снова
            say("сундук пуст, проверю через 15 минут");
            refill = true;
            steps.clear();
            typeLine(() -> "/hub", random(EMPTY_WAIT - 60, EMPTY_WAIT + 120)); // после этого начнётся новый круг
            index = -1;
            return true;
        }, SECOND, true));
    }

    private int bottleStacks(Minecraft mc) {
        int count = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack stack = mc.player.getInventory().getItem(i);
            count += Math.max(1, lots(stack)) * (rowOf(stack) >= 0 ? 1 : 0);
        }
        return count;
    }

    private static int freeSlots(LocalPlayer player) {
        int free = 0;
        for (int i = 0; i < 36; i++) {
            if (player.getInventory().getItem(i).isEmpty()) free++;
        }
        return free;
    }

    private String nextAway() {
        List<String> list = new ArrayList<>();
        for (String part : away.split("[^0-9]+")) {
            if (!part.isEmpty()) list.add(part);
        }
        return "an" + list.get(awayNumber++ % list.size());
    }

    private static Path configFile() {
        return FabricLoader.getInstance().getConfigDir().resolve("autosell.properties");
    }

    // понимает 230000, 230 000, 230к, 1.5м; при ошибке оставляет старую цену
    private static int parsePrice(String text, int fallback) {
        String t = text.toLowerCase().replace(" ", "").replace(',', '.');
        double factor = 1;
        if (t.endsWith("к") || t.endsWith("k")) factor = 1_000;
        if (t.endsWith("м") || t.endsWith("m")) factor = 1_000_000;
        if (factor > 1) t = t.substring(0, t.length() - 1);
        try {
            double value = Double.parseDouble(t) * factor;
            return value >= 1 && value <= 2_000_000_000 ? (int) Math.round(value) : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    // пусто или 0 = весь стак
    private static int parseAmount(String text) {
        String digits = text.replaceAll("[^0-9]", "");
        if (digits.isEmpty() || digits.length() > 2) return 0;
        return Integer.parseInt(digits);
    }

    private void loadConfig() {
        if (!Files.exists(configFile())) return;
        Properties config = new Properties();
        try (Reader reader = Files.newBufferedReader(configFile())) {
            config.load(reader);
            home = config.getProperty("home", home);
            away = config.getProperty("away", away);
            for (int i = 0; i < ROWS; i++) {
                itemNames[i] = config.getProperty("item" + i, itemNames[i]);
                // priceMin/priceMax: настройки прошлой версии
                String oldMin = i == 0 ? config.getProperty("priceMin", "") : "";
                String oldMax = i == 0 ? config.getProperty("priceMax", "") : "";
                priceMin[i] = parsePrice(config.getProperty("min" + i, oldMin), priceMin[i]);
                priceMax[i] = parsePrice(config.getProperty("max" + i, oldMax), priceMax[i]);
            }
            for (int i = 0; i < ROWS; i++) {
                // single: настройка прошлой версии
                String old = Boolean.parseBoolean(config.getProperty("single" + i, "false")) ? "1" : "0";
                amount[i] = parseAmount(config.getProperty("amount" + i, old));
            }
            delayMin = Math.max(1, parseAmount(config.getProperty("delayMin", String.valueOf(delayMin))));
            delayMax = Math.max(delayMin, parseAmount(config.getProperty("delayMax", String.valueOf(delayMax))));
            autostart = Boolean.parseBoolean(config.getProperty("autostart", "true"));
        } catch (IOException ignored) {
        }
    }

    private void saveConfig() {
        Properties config = new Properties();
        config.setProperty("home", home);
        config.setProperty("away", away);
        config.setProperty("delayMin", String.valueOf(delayMin));
        config.setProperty("delayMax", String.valueOf(delayMax));
        for (int i = 0; i < ROWS; i++) {
            config.setProperty("item" + i, itemNames[i]);
            config.setProperty("amount" + i, String.valueOf(amount[i]));
            config.setProperty("min" + i, String.valueOf(priceMin[i]));
            config.setProperty("max" + i, String.valueOf(priceMax[i]));
        }
        config.setProperty("autostart", String.valueOf(autostart));
        try (Writer writer = Files.newBufferedWriter(configFile())) {
            config.store(writer, "AutoSell");
        } catch (IOException e) {
            say("не удалось сохранить настройки");
        }
    }

    private class ConfigScreen extends Screen {
        private EditBox homeBox;
        private EditBox awayBox;
        private final EditBox[] nameBoxes = new EditBox[ROWS];
        private final EditBox[] minBoxes = new EditBox[ROWS];
        private final EditBox[] maxBoxes = new EditBox[ROWS];
        private final EditBox[] amountBoxes = new EditBox[ROWS];
        private EditBox delayMinBox;
        private EditBox delayMaxBox;

        ConfigScreen() {
            super(Component.literal("AutoSell"));
        }

        @Override
        protected void init() {
            int x = width / 2 - 100;
            int y = height / 2 - 122;
            homeBox = new EditBox(font, x, y, 200, 20, Component.literal("home"));
            homeBox.setValue(home);
            addRenderableWidget(homeBox);
            awayBox = new EditBox(font, x, y + 45, 200, 20, Component.literal("away"));
            awayBox.setMaxLength(200);
            awayBox.setValue(away);
            addRenderableWidget(awayBox);
            for (int i = 0; i < ROWS; i++) {
                int row = y + 90 + i * 20;
                nameBoxes[i] = box(x, row, 90, itemNames[i]);
                minBoxes[i] = box(x + 95, row, 50, priceMin[i] > 0 ? String.valueOf(priceMin[i]) : "");
                maxBoxes[i] = box(x + 150, row, 50, priceMax[i] > 0 ? String.valueOf(priceMax[i]) : "");
                amountBoxes[i] = box(x + 205, row, 30, amount[i] > 0 ? String.valueOf(amount[i]) : "");
            }
            delayMinBox = box(x + 95, y + 214, 50, String.valueOf(delayMin));
            delayMaxBox = box(x + 150, y + 214, 50, String.valueOf(delayMax));
            addRenderableWidget(Button.builder(Component.literal("Старт"), button -> {
                apply();
                onClose();
                start(true);
            }).bounds(x, y + 240, 64, 20).build());
            addRenderableWidget(Button.builder(Component.literal("Стоп"), button -> {
                onClose();
                AutoSell.this.stop("остановлено");
            }).bounds(x + 68, y + 240, 64, 20).build());
            addRenderableWidget(Button.builder(Component.literal("Сохранить"), button -> {
                apply();
                onClose();
            }).bounds(x + 136, y + 240, 64, 20).build());
            addRenderableWidget(Button.builder(autostartLabel(), button -> {
                autostart = !autostart;
                button.setMessage(autostartLabel());
                saveConfig();
            }).bounds(x, y + 262, 200, 20).build());
        }

        private EditBox box(int x, int y, int boxWidth, String value) {
            EditBox box = new EditBox(font, x, y, boxWidth, 18, Component.literal(""));
            box.setValue(value);
            addRenderableWidget(box);
            return box;
        }

        private Component autostartLabel() {
            return Component.literal("Автостарт при заходе: " + (autostart ? "вкл" : "выкл"));
        }

        private void apply() {
            String digits = homeBox.getValue().replaceAll("[^0-9]", "");
            if (!digits.isEmpty()) home = digits;
            away = awayBox.getValue().trim();
            for (int i = 0; i < ROWS; i++) {
                itemNames[i] = nameBoxes[i].getValue().trim();
                amount[i] = parseAmount(amountBoxes[i].getValue());
                int from = parsePrice(minBoxes[i].getValue(), 0);
                int to = parsePrice(maxBoxes[i].getValue(), 0);
                if (from == 0) from = to;
                if (to == 0) to = from;
                priceMin[i] = Math.min(from, to);
                priceMax[i] = Math.max(from, to);
            }
            delayMin = Math.max(1, parseAmount(delayMinBox.getValue()));
            delayMax = Math.max(delayMin, parseAmount(delayMaxBox.getValue()));
            saveConfig();
        }

        @Override
        public void render(GuiGraphics graphics, int mouseX, int mouseY, float delta) {
            super.render(graphics, mouseX, mouseY, delta);
            int x = width / 2 - 100;
            int y = height / 2 - 122;
            graphics.drawString(font, "Анка с сундуком (например 216)", x, y - 12, 0xFFFFFFFF);
            graphics.drawString(font, "Анки для продажи (через запятую)", x, y + 33, 0xFFFFFFFF);
            graphics.drawString(font, "Предмет", x, y + 78, 0xFFFFFFFF);
            graphics.drawString(font, "Цена от", x + 95, y + 78, 0xFFFFFFFF);
            graphics.drawString(font, "Цена до", x + 150, y + 78, 0xFFFFFFFF);
            graphics.drawString(font, "Кол-во", x + 205, y + 78, 0xFFFFFFFF);
            graphics.drawString(font, "Пауза, сек:", x, y + 219, 0xFFFFFFFF);
        }

        @Override
        public boolean isPauseScreen() {
            return false;
        }
    }

    // "опыт", "перки" или английское название вроде golden_apple
    private static String itemId(String name) {
        String n = name.trim().toLowerCase().replace('ё', 'е');
        return switch (n) {
            case "опыт", "пузырьки" -> "experience_bottle";
            case "перки", "перка", "перлы", "жемчуг" -> "ender_pearl";
            case "заряд ветра", "заряды ветра", "ветер" -> "wind_charge";
            case "инвиз", "инвизки", "инвизка", "невидимость" -> "invisibility";
            default -> n.replace("minecraft:", "");
        };
    }

    // номер строки настроек для предмета или -1, если его не продаём
    private int rowOf(ItemStack stack) {
        if (stack.isEmpty()) return -1;
        String id = BuiltInRegistries.ITEM.getKey(stack.getItem()).getPath();
        for (int i = 0; i < ROWS; i++) {
            if (priceMin[i] <= 0) continue;
            String wanted = itemId(itemNames[i]);
            // у всех зелий один id, поэтому инвиз узнаём по эффекту
            if (wanted.equals("invisibility") ? isInvisibility(stack) : wanted.equals(id)) return i;
        }
        return -1;
    }

    private static boolean isInvisibility(ItemStack stack) {
        PotionContents contents = stack.get(DataComponents.POTION_CONTENTS);
        if (contents == null) return false;
        // стрелы с эффектом не считаем, только зелья
        if (!BuiltInRegistries.ITEM.getKey(stack.getItem()).getPath().endsWith("potion")) return false;
        for (var effect : contents.getAllEffects()) {
            if (effect.is(MobEffects.INVISIBILITY)) return true;
        }
        return false;
    }

    private boolean hasBottle(Minecraft mc) {
        for (int i = 0; i < 36; i++) {
            if (rowOf(mc.player.getInventory().getItem(i)) >= 0) return true;
        }
        return false;
    }

    // выбирает случайную цену для предмета в руке
    private boolean prepare(LocalPlayer player) {
        int row = rowOf(player.getMainHandItem());
        if (row < 0) return false;
        price = random(priceMin[row], priceMax[row]);
        priceFloor = priceMin[row] / 2;
        command = "/ah sell " + price;
        return true;
    }

    // сколько лотов получится из этого стака (0 = не продаём)
    private int lots(ItemStack stack) {
        int row = rowOf(stack);
        if (row < 0) return 0;
        return amount[row] == 0 ? 1 : stack.getCount() / amount[row];
    }

    // в первом слоте уже лежит то, что можно выставлять как есть
    private boolean ready(ItemStack stack) {
        int row = rowOf(stack);
        return row >= 0 && (sellRest || amount[row] == 0 || stack.getCount() == amount[row]);
    }

    // клик по слоту инвентаря: button 0 = левая кнопка мыши, 1 = правая
    private void invClick(Minecraft mc, int slot, int button) {
        int menuSlot = slot < 9 ? 36 + slot : slot;
        mc.gameMode.handleInventoryMouseClick(
                mc.player.inventoryMenu.containerId, menuSlot, button, ClickType.PICKUP, mc.player);
    }

    private static int emptySlot(LocalPlayer player, int from, int to, int except) {
        for (int i = from; i < to; i++) {
            if (i != except && player.getInventory().getItem(i).isEmpty()) return i;
        }
        return -1;
    }

    private final java.util.ArrayDeque<int[]> clickQueue = new java.util.ArrayDeque<>();
    private int finishTarget = -1;
    private boolean finishRest;
    private int waitOverride;

    private void queueClick(int slot, int button) {
        clickQueue.add(new int[] {slot, button});
    }

    // повторить этот же шаг через ticks тиков
    private boolean again(int ticks) {
        index--;
        waitOverride = ticks;
        return true;
    }

    // планирует клики, чтобы сложить неполные стаки в пачку нужного размера
    private boolean merge(Minecraft mc) {
        LocalPlayer player = mc.player;
        for (int base = 0; base < 36; base++) {
            ItemStack stack = player.getInventory().getItem(base);
            int row = rowOf(stack);
            if (row < 0 || amount[row] == 0 || amount[row] > stack.getMaxStackSize()) continue;
            int total = 0;
            for (int i = 0; i < 36; i++) {
                ItemStack other = player.getInventory().getItem(i);
                if (ItemStack.isSameItemSameComponents(stack, other)) total += other.getCount();
            }
            if (total < amount[row]) continue;
            int have = stack.getCount();
            boolean planned = false;
            for (int i = 0; i < 36 && have < amount[row]; i++) {
                ItemStack other = player.getInventory().getItem(i);
                if (i == base || !ItemStack.isSameItemSameComponents(stack, other)) continue;
                int move = Math.min(other.getCount(), stack.getMaxStackSize() - have);
                if (move <= 0) break;
                queueClick(i, 0);
                queueClick(base, 0);
                if (move < other.getCount()) queueClick(i, 0);
                have += move;
                planned = true;
            }
            if (planned) return true;
        }
        return false;
    }

    // планирует клики, чтобы собрать остатки одного предмета в стак base
    private boolean mergeRest(Minecraft mc, int base) {
        LocalPlayer player = mc.player;
        ItemStack stack = player.getInventory().getItem(base);
        int have = stack.getCount();
        boolean planned = false;
        for (int i = 0; i < 36; i++) {
            ItemStack other = player.getInventory().getItem(i);
            if (i == base || !ItemStack.isSameItemSameComponents(stack, other)) continue;
            int move = Math.min(other.getCount(), stack.getMaxStackSize() - have);
            if (move <= 0) break;
            queueClick(i, 0);
            queueClick(base, 0);
            if (move < other.getCount()) queueClick(i, 0);
            have += move;
            planned = true;
        }
        return planned;
    }

    // берёт в руку следующий лот из любого слота хотбара или инвентаря
    private boolean equipBottle(Minecraft mc) {
        LocalPlayer player = mc.player;
        // клики выполняются по одному с паузой между ними
        if (!clickQueue.isEmpty()) {
            int[] c = clickQueue.poll();
            invClick(mc, c[0], c[1]);
            return again(CLICK_WAIT);
        }
        if (finishTarget >= 0) {
            player.getInventory().setSelectedSlot(finishTarget);
            finishTarget = -1;
            sellRest = finishRest;
            if (ready(player.getMainHandItem())) return prepare(player);
            say("не получилось взять нужное количество, остановлено");
            return false;
        }
        sellRest = false;
        // готовый лот уже в хотбаре: просто переключаемся на этот слот
        for (int i = 0; i < 9; i++) {
            if (!ready(player.getInventory().getItem(i))) continue;
            player.getInventory().setSelectedSlot(i);
            return prepare(player);
        }
        int source = -1;
        for (int i = 0; i < 36 && source < 0; i++) {
            if (lots(player.getInventory().getItem(i)) > 0) source = i;
        }
        if (source < 0 && merge(mc)) return again(CLICK_WAIT);
        boolean rest = false;
        if (source < 0) {
            // полных пачек нет: собираем остатки в один стак и продаём его целиком
            for (int i = 0; i < 36 && source < 0; i++) {
                if (rowOf(player.getInventory().getItem(i)) >= 0) source = i;
            }
            if (source >= 0) {
                if (mergeRest(mc, source)) return again(CLICK_WAIT);
                rest = true;
            }
        }
        if (source < 0) {
            // предметы кончились: пропускаем остальные продажи и переходим к ожиданию
            index = relistStart - 1;
            return true;
        }
        ItemStack stack = player.getInventory().getItem(source);
        int count = rest ? 0 : amount[rowOf(stack)];
        int total = stack.getCount();
        int target = emptySlot(player, 0, 9, source);
        if (count == 0 || total == count) {
            if (source < 9) {
                target = source;
            } else {
                if (target < 0) target = player.getInventory().getSelectedSlot();
                mc.gameMode.handleInventoryMouseClick(player.inventoryMenu.containerId,
                        source, target, ClickType.SWAP, player);
            }
            player.getInventory().setSelectedSlot(target);
            sellRest = rest;
            if (ready(player.getMainHandItem())) return prepare(player);
            say("не получилось взять нужное количество, остановлено");
            return false;
        }
        // нужна часть стака: для неё нужен пустой слот в хотбаре
        if (target < 0) {
            target = source == 0 ? 1 : 0;
            int empty = emptySlot(player, 9, 36, source);
            if (empty < 0) {
                say("нужен свободный слот, чтобы разделить стак, остановлено");
                return false;
            }
            queueClick(target, 0);
            queueClick(empty, 0);
        }
        queueClick(source, 0); // взять весь стак
        if (count <= total - count) {
            for (int i = 0; i < count; i++) queueClick(target, 1);
            queueClick(source, 0);
        } else {
            for (int i = 0; i < total - count; i++) queueClick(source, 1);
            queueClick(target, 0);
        }
        finishTarget = target;
        finishRest = rest;
        return again(CLICK_WAIT);
    }

    private boolean click(Minecraft mc, int slot) {
        LocalPlayer player = mc.player;
        if (player.containerMenu == player.inventoryMenu || slot >= player.containerMenu.slots.size()) {
            say("окно аукциона не открыто");
            return false;
        }
        mc.gameMode.handleInventoryMouseClick(
                player.containerMenu.containerId, slot, 0, ClickType.PICKUP, player);
        return true;
    }

    private int start(boolean repeat) {
        reconnecting = false;
        reconnectTicks = 0;
        justJoined = false;
        loop = repeat;
        LocalPlayer player = Minecraft.getInstance().player;
        if (player == null) return 0;
        if (away.replaceAll("[^0-9]", "").isEmpty()) {
            say("укажите анки для продажи: /autosell gui");
            return 0;
        }
        refill = bottleStacks(Minecraft.getInstance()) <= KEEP;
        sellServer = null;
        buildScript(); // новые цены и паузы
        ahTries = 0;
        clickQueue.clear();
        finishTarget = -1;
        waitOverride = 0;
        index = 0;
        timer = 20;
        active = true;
        say("старт, версия 15" + (repeat ? " по кругу. Стоп: /autosell stop" : ""));
        return 1;
    }

    private void tick(Minecraft mc) {
        // окно настроек открываем после того, как закроется чат
        if (openGui && mc.screen == null) {
            openGui = false;
            mc.setScreen(new ConfigScreen());
            return;
        }
        if (active) {
            if (mc.getCurrentServer() != null) lastServer = mc.getCurrentServer();
            // 10 минут без вылетов: счётчик попыток начинается заново
            if (++stableTicks > 600 * SECOND) reconnectTries = 0;
        }
        // связь оборвалась или кикнуло
        if (mc.screen instanceof DisconnectedScreen) {
            if (active) reconnecting = true;
            active = false;
            justJoined = true;
            joinTicks = 0;
            stableTicks = 0;
            if (reconnecting && autostart && lastServer != null && reconnectTries < RECONNECT_MAX
                    && ++reconnectTicks >= RECONNECT_WAIT * SECOND) {
                reconnectTicks = 0;
                reconnectTries++;
                ConnectScreen.startConnecting(new TitleScreen(), mc,
                        ServerAddress.parseString(lastServer.ip), lastServer, false, null);
            }
            return;
        }
        // вы сами вышли в меню: не переподключаемся
        if (mc.screen instanceof TitleScreen || mc.screen instanceof JoinMultiplayerScreen) {
            active = false;
            reconnecting = false;
            reconnectTicks = 0;
            reconnectTries = 0;
            justJoined = true;
            joinTicks = 0;
        }
        // автостарт: через 10 секунд после захода на сервер
        if (justJoined && autostart && !active && mc.player != null && mc.screen == null
                && ++joinTicks >= 10 * SECOND) {
            justJoined = false;
            start(true);
        }
        if (!active || mc.player == null || mc.gameMode == null) return;
        Step step = steps.get(index);
        // пока открыт чат или инвентарь, продажа стоит на паузе
        if (!step.inMenu() && mc.screen != null) return;
        // пузырьки кончились: не досиживаем паузу между продажами
        if (index > sellStart && index < relistStart && timer > SECOND && !hasBottle(mc)) timer = SECOND;
        if (--timer > 0) return;

        if (!step.action().run(mc)) {
            active = false;
            return;
        }
        int wait = step.ticks();
        if (waitOverride > 0) { wait = waitOverride; waitOverride = 0; }
        else if (wait == LETTER) wait = random(1, 4);                    // буквы набираются с разной скоростью
        else if (wait >= 10) wait += random(-wait / 6, wait / 6);   // остальные паузы тоже чуть гуляют
        timer = Math.max(1, wait);
        if (++index < steps.size()) return;
        index = 0;
        if (loop) buildScript();
        else stop("готово");
    }

    private void stop(String reason) {
        justJoined = false;
        active = false;
        say(reason);
    }

    private void say(String text) {
        LocalPlayer player = Minecraft.getInstance().player;
        if (player != null) player.displayClientMessage(Component.literal("[AutoSell] " + text), false);
    }
}
