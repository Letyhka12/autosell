package ru.autosell;

import net.fabricmc.api.ClientModInitializer;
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
import net.minecraft.client.gui.screens.ChatScreen;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.client.gui.screens.DisconnectedScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.literal;

public class AutoSell implements ClientModInitializer {
    // настройки
    private static final int DELAY_MIN = 3;      // пауза между продажами, секунды
    private static final int DELAY_MAX = 10;
    private static final int SALES = 5;        // сколько лотов выставлять
    private static final int KEEP = 5;         // осталось столько стаков или меньше: идём к сундуку
    private static final int AWAY_WAIT = 40;   // секунд сидеть на другой анке
    private static final int AFTER_JOIN = 10;  // секунд после захода до /ah
    private static final int BUTTON_SLOT = 46; // кнопка в окне /ah
    private static final int CLICKS = 5;       // сколько лотов снимать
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
    private int priceMin = 145000;    // цена выбирается случайно от priceMin
    private int priceMax = 149999;    // до priceMax, меняется в /autosell gui
    private String away = "";         // анки для ухода через запятую, пусто = /hub

    @Override
    public void onInitializeClient() {
        loadConfig();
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
        // хотбар 1
        add(mc -> { mc.player.getInventory().setSelectedSlot(0); return true; }, 0, false);
        if (refill) {
            add(mc -> { mc.player.connection.sendCommand("an" + home); return true; }, AFTER_JOIN, false);
            addChestSteps();
        }
        if (refill || sellServer == null) {
            sellServer = nextAway();
            add(mc -> { mc.player.connection.sendCommand(sellServer); return true; }, AFTER_JOIN, false);
            refill = false;
        }
        sellStart = steps.size();
        for (int i = 0; i < SALES; i++) {
            add(this::equipBottle, 1, false);
            String command = "/ah sell " + random(priceMin, priceMax);
            // вся пауза 3-10 сек, из неё вычитаем взятие пузырька и набор текста
            int pause = random(DELAY_MIN * SECOND, DELAY_MAX * SECOND)
                    - SECOND - command.length() * LETTER;
            // после последней продажи сразу идём в /hub
            typeCommand(command, i == SALES - 1 ? SECOND : pause);
        }
        // хаб, возврат на анку продажи и снятие лотов
        relistStart = steps.size();
        add(mc -> { mc.player.connection.sendCommand("hub"); return true; }, AWAY_WAIT, false);
        add(mc -> { mc.player.connection.sendCommand(sellServer); return true; }, AFTER_JOIN, false);
        int ahStep = steps.size();
        add(mc -> { mc.player.connection.sendCommand("ah"); return true; }, 2, false);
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

    // открывает чат, набирает текст по букве и отправляет
    private void typeCommand(String text, int pause) {
        for (int i = 1; i <= text.length(); i++) {
            String part = text.substring(0, i);
            boolean first = i == 1;
            steps.add(new Step(mc -> {
                if (!first && !(mc.screen instanceof ChatScreen)) return chatClosed();
                mc.setScreen(new ChatScreen(part, false));
                return true;
            }, LETTER, first ? false : true));
        }
        steps.add(new Step(mc -> {
            if (!(mc.screen instanceof ChatScreen)) return chatClosed();
            mc.player.connection.sendCommand(text.substring(1));
            mc.setScreen(null);
            return true;
        }, pause, true));
    }

    private static int random(int min, int max) {
        return ThreadLocalRandom.current().nextInt(min, max + 1);
    }

    private boolean chatClosed() {
        say("чат закрыт, остановлено");
        return false;
    }

    // набирает из сундука пузырьки, пока в инвентаре есть место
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
                if (player.getInventory().getFreeSlot() < 0) {
                    index = closeStep - 1;
                    return true;
                }
                // последние 36 слотов окна принадлежат игроку, остальные сундуку
                for (int slot = 0; slot < player.containerMenu.slots.size() - 36; slot++) {
                    if (!player.containerMenu.slots.get(slot).getItem().is(Items.EXPERIENCE_BOTTLE)) continue;
                    mc.gameMode.handleInventoryMouseClick(
                            player.containerMenu.containerId, slot, 0, ClickType.QUICK_MOVE, player);
                    return true;
                }
                index = closeStep - 1; // в сундуке больше нет пузырьков
                return true;
            }, 3, true));
        }
        steps.add(new Step(mc -> {
            mc.player.closeContainer();
            if (bottleStacks(mc) > 0) return true;
            // сундук пуст: уходим в хаб, через 15 минут проверяем снова
            say("сундук пуст, проверю через 15 минут");
            mc.player.connection.sendCommand("hub");
            refill = true;
            steps.clear();
            add(m -> true, EMPTY_WAIT, false); // после этого шага начнётся новый круг
            index = -1;
            return true;
        }, SECOND, true));
    }

    private static int bottleStacks(Minecraft mc) {
        int count = 0;
        for (int i = 0; i < 36; i++) {
            if (mc.player.getInventory().getItem(i).is(Items.EXPERIENCE_BOTTLE)) count++;
        }
        return count;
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

    private void loadConfig() {
        if (!Files.exists(configFile())) return;
        Properties config = new Properties();
        try (Reader reader = Files.newBufferedReader(configFile())) {
            config.load(reader);
            home = config.getProperty("home", home);
            away = config.getProperty("away", away);
            priceMin = parsePrice(config.getProperty("priceMin", ""), priceMin);
            priceMax = parsePrice(config.getProperty("priceMax", ""), priceMax);
            autostart = Boolean.parseBoolean(config.getProperty("autostart", "true"));
        } catch (IOException ignored) {
        }
    }

    private void saveConfig() {
        Properties config = new Properties();
        config.setProperty("home", home);
        config.setProperty("away", away);
        config.setProperty("priceMin", String.valueOf(priceMin));
        config.setProperty("priceMax", String.valueOf(priceMax));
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
        private EditBox minBox;
        private EditBox maxBox;

        ConfigScreen() {
            super(Component.literal("AutoSell"));
        }

        @Override
        protected void init() {
            int x = width / 2 - 100;
            int y = height / 2 - 60;
            homeBox = new EditBox(font, x, y, 200, 20, Component.literal("home"));
            homeBox.setValue(home);
            addRenderableWidget(homeBox);
            awayBox = new EditBox(font, x, y + 45, 200, 20, Component.literal("away"));
            awayBox.setMaxLength(200);
            awayBox.setValue(away);
            addRenderableWidget(awayBox);
            minBox = new EditBox(font, x, y + 90, 95, 20, Component.literal("price from"));
            minBox.setValue(String.valueOf(priceMin));
            addRenderableWidget(minBox);
            maxBox = new EditBox(font, x + 105, y + 90, 95, 20, Component.literal("price to"));
            maxBox.setValue(String.valueOf(priceMax));
            addRenderableWidget(maxBox);
            addRenderableWidget(Button.builder(Component.literal("Старт"), button -> {
                apply();
                onClose();
                start(true);
            }).bounds(x, y + 125, 64, 20).build());
            addRenderableWidget(Button.builder(Component.literal("Стоп"), button -> {
                onClose();
                AutoSell.this.stop("остановлено");
            }).bounds(x + 68, y + 125, 64, 20).build());
            addRenderableWidget(Button.builder(Component.literal("Сохранить"), button -> {
                apply();
                onClose();
            }).bounds(x + 136, y + 125, 64, 20).build());
            addRenderableWidget(Button.builder(autostartLabel(), button -> {
                autostart = !autostart;
                button.setMessage(autostartLabel());
                saveConfig();
            }).bounds(x, y + 149, 200, 20).build());
        }

        private Component autostartLabel() {
            return Component.literal("Автостарт при заходе: " + (autostart ? "вкл" : "выкл"));
        }

        private void apply() {
            String digits = homeBox.getValue().replaceAll("[^0-9]", "");
            if (!digits.isEmpty()) home = digits;
            away = awayBox.getValue().trim();
            priceMin = parsePrice(minBox.getValue(), priceMin);
            priceMax = parsePrice(maxBox.getValue(), priceMax);
            if (priceMin > priceMax) {
                int swap = priceMin;
                priceMin = priceMax;
                priceMax = swap;
            }
            saveConfig();
        }

        @Override
        public void render(GuiGraphics graphics, int mouseX, int mouseY, float delta) {
            super.render(graphics, mouseX, mouseY, delta);
            int x = width / 2 - 100;
            int y = height / 2 - 60;
            graphics.drawString(font, "Анка с сундуком (например 216)", x, y - 12, 0xFFFFFFFF);
            graphics.drawString(font, "Анки для продажи (через запятую)", x, y + 33, 0xFFFFFFFF);
            graphics.drawString(font, "Цена от", x, y + 78, 0xFFFFFFFF);
            graphics.drawString(font, "Цена до", x + 105, y + 78, 0xFFFFFFFF);
        }

        @Override
        public boolean isPauseScreen() {
            return false;
        }
    }

    private static boolean hasBottle(Minecraft mc) {
        for (int i = 0; i < 36; i++) {
            if (mc.player.getInventory().getItem(i).is(Items.EXPERIENCE_BOTTLE)) return true;
        }
        return false;
    }

    private boolean equipBottle(Minecraft mc) {
        LocalPlayer player = mc.player;
        if (player.getInventory().getItem(0).is(Items.EXPERIENCE_BOTTLE)) return true;
        for (int i = 1; i < 36; i++) {
            ItemStack stack = player.getInventory().getItem(i);
            if (!stack.is(Items.EXPERIENCE_BOTTLE)) continue;
            int menuSlot = i < 9 ? 36 + i : i;
            // меняем местами найденный стак и первый слот хотбара
            mc.gameMode.handleInventoryMouseClick(
                    player.inventoryMenu.containerId, menuSlot, 0, ClickType.SWAP, player);
            return true;
        }
        // пузырьки кончились: пропускаем остальные продажи и переходим к ожиданию
        index = relistStart - 1;
        return true;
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
        index = 0;
        timer = 20;
        active = true;
        say("старт" + (repeat ? " по кругу. Стоп: /autosell stop" : ""));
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
        timer = Math.max(1, step.ticks());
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
