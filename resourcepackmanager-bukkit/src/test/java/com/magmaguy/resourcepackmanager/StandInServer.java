package com.magmaguy.resourcepackmanager;

import org.bukkit.Bukkit;
import org.bukkit.Server;
import org.bukkit.plugin.PluginDescriptionFile;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.plugin.java.JavaPluginLoader;
import org.bukkit.scheduler.BukkitScheduler;
import org.bukkit.scheduler.BukkitTask;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/** The few server calls some code needs outside a server. Scheduled work is recorded, never run by itself. */
public final class StandInServer implements AutoCloseable {
    public final List<String> warnings = new CopyOnWriteArrayList<>();
    public final Deque<Runnable> asyncTasks = new ArrayDeque<>();
    public Runnable asyncTimer;
    /** How often the plugin was disabled. */
    public static int disabled;

    public StandInServer(File dataFolder) throws ReflectiveOperationException {
        Logger logger = Logger.getAnonymousLogger();
        logger.setUseParentHandlers(false);
        logger.addHandler(new Handler() {
            @Override public void publish(LogRecord record) {
                if (record.getLevel().intValue() >= Level.WARNING.intValue()) warnings.add(record.getMessage());
            }
            @Override public void flush() { }
            @Override public void close() { }
        });
        BukkitScheduler scheduler = (BukkitScheduler) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{BukkitScheduler.class}, (proxy, method, arguments) -> {
                    if (method.getName().equals("runTaskTimerAsynchronously")) asyncTimer = (Runnable) arguments[1];
                    else if (method.getName().equals("runTaskAsynchronously")) asyncTasks.add((Runnable) arguments[1]);
                    return method.getReturnType() == BukkitTask.class ? stub(BukkitTask.class, Map.of()) : null;
                });
        Server server = stub(Server.class, Map.of("getLogger", logger, "getScheduler", scheduler,
                "getPluginManager", stub(PluginManager.class, Map.of("isPluginEnabled", true)),
                "getName", "test", "getVersion", "test", "getBukkitVersion", "test",
                "getOnlinePlayers", List.of(), "getPort", 25565));
        set(Bukkit.class, "server", server);
        ResourcePackManager.plugin = new TestPlugin(new JavaPluginLoader(server), dataFolder);
    }

    @Override
    public void close() throws ReflectiveOperationException {
        ResourcePackManager.plugin = null;
        set(Bukkit.class, "server", null);
    }

    /** An implementation of {@code type} that answers the named methods and nothing else. */
    @SuppressWarnings("unchecked")
    public static <T> T stub(Class<T> type, Map<String, Object> answers) {
        return (T) Proxy.newProxyInstance(StandInServer.class.getClassLoader(), new Class<?>[]{type},
                (proxy, method, arguments) -> {
                    if (answers.containsKey(method.getName())) return answers.get(method.getName());
                    if (method.getReturnType() == boolean.class) return false;
                    if (method.getReturnType() == int.class) return 0;
                    return null;
                });
    }

    public static void set(Class<?> owner, String name, Object value) throws ReflectiveOperationException {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        field.set(null, value);
    }

    private static final class TestPlugin extends JavaPlugin {
        @SuppressWarnings("deprecation")
        private TestPlugin(JavaPluginLoader loader, File dataFolder) {
            super(loader, new PluginDescriptionFile("ResourcePackManager", "test", "test"), dataFolder, dataFolder);
        }

        @Override
        public void onDisable() {
            disabled++;
        }
    }
}
