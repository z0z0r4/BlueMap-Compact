/*
 * This file is part of BlueMap, licensed under the MIT License (MIT).
 *
 * Copyright (c) Blue (Lukas Rieger) <https://bluecolored.de>
 * Copyright (c) contributors
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in
 * all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
 * THE SOFTWARE.
 */
package de.bluecolored.bluemap.cli;

import de.bluecolored.bluemap.api.gson.MarkerGson;
import de.bluecolored.bluemap.common.BlueMapConfiguration;
import de.bluecolored.bluemap.common.BlueMapService;
import de.bluecolored.bluemap.common.MissingResourcesException;
import de.bluecolored.bluemap.common.addons.AddonLoader;
import de.bluecolored.bluemap.common.api.BlueMapAPIImpl;
import de.bluecolored.bluemap.common.commands.TextFormat;
import de.bluecolored.bluemap.common.config.*;
import de.bluecolored.bluemap.common.live.LiveMarkersDataSupplier;
import de.bluecolored.bluemap.common.metrics.Metrics;
import de.bluecolored.bluemap.common.plugin.MapUpdateService;
import de.bluecolored.bluemap.common.rendermanager.MapUpdatePreparationTask;
import de.bluecolored.bluemap.common.rendermanager.RenderManager;
import de.bluecolored.bluemap.common.rendermanager.RenderTask;
import de.bluecolored.bluemap.common.rendermanager.TileUpdateStrategy;
import de.bluecolored.bluemap.common.rendermanager.WorldRegionUpdateTask;
import de.bluecolored.bluemap.common.web.*;
import de.bluecolored.bluemap.common.web.http.HttpRequestHandler;
import de.bluecolored.bluemap.common.web.http.HttpServer;
import de.bluecolored.bluemap.core.BlueMap;
import de.bluecolored.bluemap.core.logger.Logger;
import de.bluecolored.bluemap.core.map.ActivityMaskScanner;
import de.bluecolored.bluemap.core.map.BmMap;
import de.bluecolored.bluemap.core.map.TextureGallery;
import de.bluecolored.bluemap.core.map.hires.HiresModelManager;
import de.bluecolored.bluemap.core.map.hires.HiresFormat;
import de.bluecolored.bluemap.core.map.lowres.LowresFormat;
import de.bluecolored.bluemap.core.map.lowres.LowresTileManager;
import de.bluecolored.bluemap.core.map.mask.ActivityMask;
import de.bluecolored.bluemap.core.map.mask.HiddenMaskIO;
import de.bluecolored.bluemap.core.map.mask.Mask;
import de.bluecolored.bluemap.core.map.renderstate.MapChunkState;
import de.bluecolored.bluemap.core.map.renderstate.MapRegionState;
import de.bluecolored.bluemap.core.map.renderstate.MapTileState;
import de.bluecolored.bluemap.core.map.renderstate.TileState;
import de.bluecolored.bluemap.core.resources.pack.datapack.DataPack;
import de.bluecolored.bluemap.core.resources.pack.resourcepack.ResourcePack;
import de.bluecolored.bluemap.core.storage.MapStorage;
import de.bluecolored.bluemap.core.storage.compression.Compression;
import de.bluecolored.bluemap.core.storage.file.FileMapStorage;
import de.bluecolored.bluemap.core.util.DeletingPathVisitor;
import de.bluecolored.bluemap.core.util.FileHelper;
import de.bluecolored.bluemap.core.util.Grid;
import de.bluecolored.bluemap.core.util.Key;
import de.bluecolored.bluemap.core.world.World;
import de.bluecolored.bluemap.core.world.WorldLoader;
import com.flowpowered.math.vector.Vector2i;
import de.bluecolored.bluemap.common.config.storage.FileConfig;
import de.bluecolored.bluemap.common.config.storage.SQLConfig;
import de.bluecolored.bluemap.common.config.storage.StorageConfig;
import org.apache.commons.cli.*;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.io.Writer;
import java.net.BindException;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import java.util.stream.Stream;

public class BlueMapCLI {

    private static boolean shutdownInProgress = false;

    private String minecraftVersion = null;
    private Path configFolder = Path.of("config");
    private Path modsFolder = null;


    public void renderMaps(BlueMapService blueMap, boolean watch, TileUpdateStrategy force, boolean forceGenerateWebapp,
                           @Nullable String mapsToRender) throws ConfigurationException, IOException, InterruptedException {

        if (blueMap.getConfig().getWebappConfig().isEnabled())
            blueMap.createOrUpdateWebApp(forceGenerateWebapp);

        //try load resources
        blueMap.getOrLoadResourcePack();

        //create renderManager
        RenderManager renderManager = new RenderManager();

        //load maps
        Predicate<String> mapFilter = mapId -> true;
        if (mapsToRender != null) {
            Set<String> mapsToRenderSet = Set.of(mapsToRender.split(","));
            mapFilter = mapsToRenderSet::contains;
        }
        Map<String, BmMap> maps = blueMap.getOrLoadMaps(mapFilter);

        //watcher
        List<MapUpdateService> mapUpdateServices = new ArrayList<>();
        if (watch) {
            for (BmMap map : maps.values()) {
                try {
                    MapUpdateService watcher = MapUpdateService.builder()
                            .renderManager(renderManager)
                            .map(map)
                            .lastFullUpdate(Instant.now())
                            .fullUpdateInterval(blueMap.getConfig().getCoreConfig().getFullUpdateInterval())
                            .regionUpdateCooldown(blueMap.getConfig().getCoreConfig().getUpdateCooldown())
                            .regionCheckInterval(blueMap.getConfig().getCoreConfig().getRegionFileCheckInterval())
                            .verbose(true)
                            .build();
                    watcher.start();
                    mapUpdateServices.add(watcher);
                } catch (IOException ex) {
                    Logger.global.logError("Failed to create update-watcher for map: " + map.getId() +
                            " (This means the map might not automatically update)", ex);
                } catch (UnsupportedOperationException ex) {
                    Logger.global.logWarning("Update-watcher for map '" + map.getId() + "' is not supported for the world-type." +
                            " (This means the map might not automatically update)");
                }
            }
        }

        //update all maps
        maps.values().stream()
                .sorted(Comparator.comparing(bmMap -> bmMap.getMapSettings().getSorting()))
                .forEach(map -> {
                    renderManager.scheduleRenderTask(MapUpdatePreparationTask.builder()
                            .map(map)
                            .force(force)
                            .taskConsumer(renderManager::scheduleRenderTaskNext)
                            .build());
                });

        // enable api
        BlueMapAPIImpl api = new BlueMapAPIImpl(blueMap, null);
        api.register();

        Logger.global.logInfo("Start updating " + maps.size() + " maps ...");

        // start rendering
        renderManager.start(
                blueMap.getConfig().getCoreConfig().resolveRenderThreadCount(),
                blueMap.getConfig().getCoreConfig().getRenderThreadPriority()
        );

        Timer timer = new Timer("BlueMap-CLI-Timer", true);
        TimerTask updateInfoTask = new TimerTask() {

            boolean wasIdle = false;

            @Override
            public void run() {
                RenderTask task = renderManager.getCurrentRenderTask();

                if (task == null){
                    if (!wasIdle) Logger.global.logInfo("Waiting for changes on the world-files...");
                    wasIdle = true;
                    return;
                }
                wasIdle = false;

                double progress = task.estimateProgress();
                long etaMs = renderManager.estimateCurrentRenderTaskTimeRemaining();

                String eta = "";
                if (etaMs > 0) {
                    Duration duration = Duration.of(etaMs, ChronoUnit.MILLIS);
                    eta = " (ETA: %s)".formatted(TextFormat.duration(duration));
                }
                Logger.global.logInfo(task.getDescription() + ": " + (Math.round(progress * 100000) / 1000.0) + "%" + eta);
            }
        };
        timer.schedule(updateInfoTask, TimeUnit.SECONDS.toMillis(10), TimeUnit.SECONDS.toMillis(10));

        Timer saveTimer = new Timer("BlueMap-CLI-SaveTimer", true);
        TimerTask saveTask = new TimerTask() {
            @Override
            public void run() {
                for (BmMap map : maps.values()) {
                    map.save();
                }
            }
        };
        saveTimer.scheduleAtFixedRate(saveTask, TimeUnit.MINUTES.toMillis(2), TimeUnit.MINUTES.toMillis(2));

        Runnable shutdown = () -> {
            Logger.global.logInfo("Stopping...");
            api.unregister();

            updateInfoTask.cancel();
            saveTask.cancel();
            timer.cancel();
            saveTimer.cancel();

            mapUpdateServices.forEach(MapUpdateService::close);
            mapUpdateServices.clear();

            renderManager.removeAllRenderTasks();
            try {
                renderManager.awaitIdle(true);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }

            renderManager.stop();
            try {
                renderManager.awaitShutdown();
            } catch (InterruptedException e) {
                Logger.global.logError("Unexpected interruption: ", e);
            }

            Logger.global.logInfo("Saving...");
            saveTask.run();

            Logger.global.logInfo("Stopped.");
        };

        Thread shutdownHook = new Thread(() -> {
            shutdownInProgress = true;
            shutdown.run();
        }, "BlueMap-CLI-ShutdownHook");
        Runtime.getRuntime().addShutdownHook(shutdownHook);

        //metrics report
        if (blueMap.getConfig().getCoreConfig().isMetrics()) Metrics.sendReportAsync(
                "cli",
                blueMap.getOrLoadMinecraftVersion().getId()
        );

        // wait until done, then shutdown if not watching
        Thread.ofPlatform().name("BlueMap-CLI-Render").start(() -> {
            try {
                renderManager.awaitIdle();
            } catch (InterruptedException ignore) {}

            if (shutdownInProgress) return;

            Logger.global.logInfo("Your maps are now all up-to-date!");

            if (!watch) {
                Runtime.getRuntime().removeShutdownHook(shutdownHook);
                shutdown.run();
            }
        });
    }

    public void updateMarkers(BlueMapService blueMap, @Nullable String mapsToUpdate) {
        Predicate<String> mapFilter = mapId -> true;
        if (mapsToUpdate != null) {
            Set<String> mapsToRenderSet = Set.of(mapsToUpdate.split(","));
            mapFilter = mapsToRenderSet::contains;
        }

        for (Map.Entry<String, MapConfig> entry : blueMap.getConfig().getMapConfigs().entrySet()) {
            String mapId = entry.getKey();
            MapConfig mapConfig = entry.getValue();

            if (!mapFilter.test(mapId)) continue;

            try {
                MapStorage storage = blueMap.getOrLoadStorage(mapConfig.getStorage()).map(mapId);
                storage.markers().write((Writer writer) -> MarkerGson.INSTANCE.toJson(mapConfig.parseMarkerSets(), writer));
                Logger.global.logInfo("Updated markers for map '" + mapId + "'");
            } catch (Exception ex) {
                Logger.global.logError("Failed to save markers for map '" + mapId + "'!", ex);
            }
        }
    }

    public void startWebserver(BlueMapService blueMap, boolean verbose) throws IOException, ConfigurationException, InterruptedException {
        Logger.global.logInfo("Starting webserver ...");

        WebserverConfig config = blueMap.getConfig().getWebserverConfig();
        FileHelper.createDirectories(config.getWebroot());

        RoutingRequestHandler routingRequestHandler = new RoutingRequestHandler();

        // default route
        routingRequestHandler.mount("/", new FileRequestHandler(config.getWebroot()));

        // map route
        for (var mapConfigEntry : blueMap.getConfig().getMapConfigs().entrySet()) {
            MapStorage storage = blueMap.getOrLoadStorage(mapConfigEntry.getValue().getStorage())
                    .map(mapConfigEntry.getKey());
            BmMap map = blueMap.getMaps().get(mapConfigEntry.getKey());

            MapRequestHandler mapRequestHandler = map != null ?
                    new MapRequestHandler(map, null, new LiveMarkersDataSupplier(map.getMarkerSets()), config.isSseEnabled()) :
                    new MapRequestHandler(storage);

            routingRequestHandler.mount("/maps/" + mapConfigEntry.getKey(), mapRequestHandler);
        }

        List<Logger> webLoggerList = new ArrayList<>();
        if (verbose) webLoggerList.add(Logger.stdOut(true));
        if (config.getLog().getFile() != null) {
            ZonedDateTime zdt = ZonedDateTime.ofInstant(Instant.now(), ZoneId.systemDefault());
            webLoggerList.add(Logger.file(
                    Path.of(String.format(config.getLog().getFile(), zdt)),
                    config.getLog().isAppend()
            ));
        }

        HttpRequestHandler handler = new BlueMapResponseModifier(routingRequestHandler, config.getAdditionalHeaders());
        handler = new LoggingRequestHandler(
                handler,
                config.getLog().getFormat(),
                Logger.combine(webLoggerList)
        );

        try {
            HttpServer webServer = new HttpServer("BlueMap-Webserver", handler);
            webServer.bind(new InetSocketAddress(
                    config.resolveIp(),
                    config.getPort()
            ));
            webServer.start();
        } catch (UnknownHostException ex) {
            throw new ConfigurationException("BlueMap failed to resolve the ip in your webserver-config.\n" +
                    "Check if that is correctly configured.", ex);
        } catch (BindException ex) {
            throw new ConfigurationException("BlueMap failed to bind to the configured address.\n" +
                    "This usually happens when the configured port (" + config.getPort() + ") is already in use by some other program.", ex);
        } catch (IOException ex) {
            throw new ConfigurationException("""
                    BlueMap failed to initialize the webserver.
                    Check your webserver-config if everything is configured correctly.
                    (Make sure you DON'T use the same port for bluemap that you also use for your minecraft server)""", ex);
        }
    }

    public static void main(String[] args) {
        CommandLineParser parser = new DefaultParser();

        BlueMapCLI cli = new BlueMapCLI();
        BlueMapService blueMap = null;

        try {
            CommandLine cmd = parser.parse(BlueMapCLI.createOptions(), args, false);

            if (cmd.hasOption("b")) {
                Logger.global.clear();
                Logger.global.put(Logger.stdOut(true));
            }

            if (cmd.hasOption("l")) {
                Logger.global.put(Logger.file(Path.of(cmd.getOptionValue("l")), cmd.hasOption("a")));
            }

            //help
            if (cmd.hasOption("h")) {
                BlueMapCLI.printHelp();
                return;
            }

            //version
            if (cmd.hasOption("V")) {
                BlueMapCLI.printVersion();
                return;
            }

            //config folder
            if (cmd.hasOption("c")) {
                cli.configFolder = Path.of(cmd.getOptionValue("c"));
                FileHelper.createDirectories(cli.configFolder);
            }

            //mods folder
            if (cmd.hasOption("n")) {
                cli.modsFolder = Path.of(cmd.getOptionValue("n"));
                if (!Files.isDirectory(cli.modsFolder)) {
                    throw new ConfigurationException("Mods folder does not exist: " + cli.modsFolder);
                }
            }

            //minecraft version
            if (cmd.hasOption("v")) {
                cli.minecraftVersion = cmd.getOptionValue("v");
            }

            // load addons
            Path packsFolder = cli.configFolder.resolve("packs");
            Files.createDirectories(packsFolder);
            AddonLoader.INSTANCE.tryLoadAddons(packsFolder);

            // load configs
            BlueMapConfigManager configs = BlueMapConfigManager.builder()
                    .minecraftVersion(cli.minecraftVersion)
                    .configRoot(cli.configFolder)
                    .modsFolder(cli.modsFolder)
                    .packsFolder(packsFolder)
                    .usePluginConfig(false)
                    .isCli(true)
                    .defaultDataFolder(Path.of("data"))
                    .defaultWebroot(Path.of("web"))
                    .build();

            //apply new file-logger config
            CoreConfig coreConfig = configs.getCoreConfig();
            if (coreConfig.getLog().getFile() != null) {
                ZonedDateTime zdt = ZonedDateTime.ofInstant(Instant.now(), ZoneId.systemDefault());
                Logger.global.put(Logger.file(
                        Path.of(String.format(coreConfig.getLog().getFile(), zdt)),
                        coreConfig.getLog().isAppend()
                ));
            }

            blueMap = new BlueMapService(configs);
            boolean noActions = true;

            if (cmd.hasOption("dry-run")) {
                noActions = false;
                TileUpdateStrategy force = TileUpdateStrategy.FORCE_NONE;
                if (cmd.hasOption("f")) force = TileUpdateStrategy.FORCE_ALL;
                else if (cmd.hasOption("e")) force = TileUpdateStrategy.FORCE_EDGE;
                String mapsToCheck = cmd.getOptionValue("m", (String) null);
                cli.dryRunMaps(blueMap, force, mapsToCheck);
                return;
            }

            if (cmd.hasOption("estimate") || cmd.hasOption("benchmark-sample")) {
                noActions = false;
                String mapsToEstimate = cmd.getOptionValue("m", (String) null);
                int benchSample = 0;
                if (cmd.hasOption("benchmark-sample")) {
                    try {
                        benchSample = Integer.parseInt(cmd.getOptionValue("benchmark-sample").trim());
                    } catch (NumberFormatException ex) {
                        throw new ConfigurationException("Invalid --benchmark-sample value: expected a positive integer.");
                    }
                    if (benchSample <= 0) {
                        throw new ConfigurationException("Invalid --benchmark-sample value: must be > 0.");
                    }
                }
                cli.estimateMaps(blueMap, mapsToEstimate, benchSample);
                return;
            }

            if (cmd.hasOption("r") || cmd.hasOption("f") || cmd.hasOption("u") || cmd.hasOption("e")) {
                noActions = false;

                boolean watch = cmd.hasOption("u");
                TileUpdateStrategy force = TileUpdateStrategy.FORCE_NONE;
                if (cmd.hasOption("f")) force = TileUpdateStrategy.FORCE_ALL;
                else if (cmd.hasOption("e")) force = TileUpdateStrategy.FORCE_EDGE;
                boolean generateWebappFiles = cmd.hasOption("g");
                String mapsToRender = cmd.getOptionValue("m", (String) null);
                cli.renderMaps(blueMap, watch, force, generateWebappFiles, mapsToRender);
            } else {
                if (cmd.hasOption("markers")) {
                    noActions = false;
                    String mapsToUpdate = cmd.getOptionValue("m", (String) null);
                    cli.updateMarkers(blueMap, mapsToUpdate);
                }
                if (cmd.hasOption("g")) {
                    noActions = false;
                    blueMap.createOrUpdateWebApp(true);
                }
                if (cmd.hasOption("s")) {
                    noActions = false;
                    blueMap.createOrUpdateWebApp(false);
                }
            }

            if (cmd.hasOption("w")) {
                noActions = false;
                cli.startWebserver(blueMap, cmd.hasOption("b"));
            }

            // if nothing has been defined to do
            if (noActions) {
                Logger.global.logInfo("Generated default config files for you, here: " + cli.configFolder.toAbsolutePath().normalize() + "\n");

                //create resourcepacks folder
                FileHelper.createDirectories(cli.configFolder.resolve("packs"));

                //print help
                BlueMapCLI.printHelp();
                System.exit(1);
            }

        } catch (MissingResourcesException e) {
            Logger.global.logWarning("BlueMap is missing important resources!");
            Logger.global.logWarning("You must accept the required file download in order for BlueMap to work!");
            if (blueMap != null) {
                BlueMapConfiguration configProvider = blueMap.getConfig();
                if (configProvider instanceof BlueMapConfigManager) {
                    Logger.global.logWarning("Please check: " + ((BlueMapConfigManager) configProvider).getConfigManager().resolveConfigFile(BlueMapConfigManager.CORE_CONFIG_NAME).toAbsolutePath().normalize());
                }
            }
            System.exit(2);
        } catch (ParseException e) {
            Logger.global.logError("Failed to parse provided arguments!", e);
            BlueMapCLI.printHelp();
            System.exit(1);
        } catch (ConfigurationException e) {
            e.printLog(Logger.global);
            System.exit(1);
        } catch (IOException e) {
            Logger.global.logError("An IO-error occurred!", e);
            System.exit(1);
        } catch (InterruptedException ex) {
            System.exit(1);
        } catch (RuntimeException e) {
            Logger.global.logError("An unexpected error occurred!", e);
            System.exit(1);
        }
    }

    private static Options createOptions() {
        Options options = new Options();

        options.addOption("h", "help", false, "Displays this message");

        options.addOption(
                Option.builder("c")
                .longOpt("config")
                .hasArg()
                .argName("config-folder")
                .desc("Sets path of the folder containing the configuration-files to use (configurations will be generated here if they don't exist)")
                .get()
            );

        options.addOption(
            Option.builder("n")
                .longOpt("mods")
                .hasArg()
                .argName("mods-folder")
                .desc("Sets path of the folder containing the mods that contain extra resources for rendering.")
                .get()
        );

        options.addOption(
                Option.builder("v")
                .longOpt("mc-version")
                .hasArg()
                .argName("mc-version")
                .desc("Sets the minecraft-version, used e.g. to load resource-packs correctly. Defaults to the latest compatible version.")
                .get()
            );

        options.addOption(
                Option.builder("l")
                .longOpt("log-file")
                .hasArg()
                .argName("file-name")
                .desc("Sets a file to save the log to. If not specified, no log will be saved.")
                .get()
            );
        options.addOption("a", "append", false, "Causes log save file to be appended rather than replaced.");

        options.addOption("w", "webserver", false, "Starts the web-server, configured in the 'webserver.conf' file");
        options.addOption("b", "verbose", false, "Causes the web-server to log requests to the console");

        options.addOption("g", "generate-webapp", false, "Generates the files for the web-app to the folder configured in the 'webapp.conf' file");
        options.addOption("s", "generate-websettings", false, "Updates the settings.json for the web-app");

        options.addOption("r", "render", false, "Renders the maps configured in the 'render.conf' file");
        options.addOption("e", "fix-edges", false, "Forces rendering the map-edges, instead of only rendering chunks that have been modified since the last render");
        options.addOption("f", "force-render", false, "Forces rendering everything, instead of only rendering chunks that have been modified since the last render");
        options.addOption("m", "maps", true, "A comma-separated list of map-id's that should be rendered. Example: 'world,nether'");

        options.addOption(null, "markers", false, "Updates the map-markers based on the map configs");

        options.addOption("u", "watch", false, "Watches for file-changes after rendering and updates the map");
        options.addOption(null, "dry-run", false, "Simulates a map render/update against existing render-state and world files without modifying any files on disk");
        options.addOption(null, "estimate", false, "Fast multi-threaded world pre-scan estimating activity coverage, storage, and render ETA without modifying output storage");
        options.addOption(null, "benchmark-sample", true, "Implies --estimate; renders N evenly strided sample tiles into an isolated temp directory for measured throughput and disk estimates");

        options.addOption("V", "version", false, "Print the current BlueMap version");

        return options;
    }

    private static void printHelp() {
        HelpFormatter formatter = new HelpFormatter();

        String command = getCliCommand();

        @SuppressWarnings("StringBufferReplaceableByString")
        StringBuilder footer = new StringBuilder();
        footer.append("Examples:\n\n");
        footer.append(command).append(" -c './config/'\n");
        footer.append("Generates the default/example configurations in a folder named 'config' if they are not already present\n\n");
        footer.append(command).append(" -r\n");
        footer.append("Render the configured maps\n\n");
        footer.append(command).append(" -w\n");
        footer.append("Start only the webserver without doing anything else\n\n");
        footer.append(command).append(" -ru\n");
        footer.append("Render the configured maps and then keeps watching the world-files and updates the map once something changed.\n\n");

        formatter.printHelp(command + " [options]", "\nOptions:", createOptions(), "\n" + footer);
    }

    public void dryRunMaps(BlueMapService blueMap, TileUpdateStrategy force, @Nullable String mapsToCheck)
            throws ConfigurationException, IOException, InterruptedException {
        Predicate<String> mapFilter = mapId -> true;
        if (mapsToCheck != null) {
            Set<String> set = Set.of(mapsToCheck.split(","));
            mapFilter = set::contains;
        }
        int threads = Math.max(1, blueMap.getConfig().getCoreConfig().resolveRenderThreadCount());
        Grid regionGrid = new Grid(512);
        Grid chunkGrid = new Grid(16);

        for (Map.Entry<String, MapConfig> entry : blueMap.getConfig().getMapConfigs().entrySet()) {
            String mapId = entry.getKey();
            MapConfig mapConfig = entry.getValue();
            if (!mapFilter.test(mapId)) continue;
            mapConfig.checkLegacy();

            Path worldFolder = mapConfig.getWorld();
            if (worldFolder == null) continue;

            long t0 = System.nanoTime();
            Path dimDir = resolveWorldDimensionDir(worldFolder, mapConfig.getDimension());
            Path regionDir = dimDir.resolve("region");
            Grid tileGrid = new Grid(mapConfig.getHiresTileSize(), 2);

            MapStorage storage = blueMap.getOrLoadStorage(mapConfig.getStorage()).map(mapId);
            MapTileState tileState = new MapTileState(storage.tileState());
            MapChunkState chunkState = new MapChunkState(storage.chunkState());
            MapRegionState regionState = new MapRegionState(storage.regionState());

            Mask prevHidden = BmMap.loadMaskState(storage, BmMap.HIDDEN_MASKS_STATE_FILE);
            Mask prevLowres = BmMap.loadMaskState(storage, BmMap.LOWRES_MASKS_STATE_FILE);
            Mask deltaHidden = HiddenMaskIO.computeDeltaMask(prevHidden, mapConfig.getHiddenMask());
            Mask deltaLowres = HiddenMaskIO.computeDeltaMask(prevLowres, mapConfig.getLowresMask());

            // Bind any ActivityMask instances read-only (reuses rstate/activity-seeds.dat without writing!)
            List<ActivityMask> activityMasks = new ArrayList<>(4);
            ActivityMask.collect(mapConfig.getHiresMask(), activityMasks);
            ActivityMask.collect(mapConfig.getLowresMask(), activityMasks);
            ActivityMask.collect(mapConfig.getHiddenMask(), activityMasks);
            ActivityMask.collect(deltaHidden, activityMasks);
            ActivityMask.collect(deltaLowres, activityMasks);
            if (!activityMasks.isEmpty()) {
                ActivityMaskScanner.bindActivityMasks(
                        dimDir,
                        mapConfig.getEffectiveAnyRenderMask(),
                        activityMasks,
                        threads,
                        storage::renderStateMeta,
                        true,
                        null
                );
            }

            // Collect candidate regions from world region/*.mca + tracked regions in regionState
            Map<Vector2i, Path> worldRegionFiles = new HashMap<>();
            if (Files.isDirectory(regionDir)) {
                try (Stream<Path> files = Files.list(regionDir)) {
                    files.forEach(p -> {
                        String fn = p.getFileName().toString();
                        if (!fn.startsWith("r.") || !fn.endsWith(".mca")) return;
                        String[] parts = fn.split("\\.");
                        if (parts.length != 4) return;
                        try {
                            int rx = Integer.parseInt(parts[1]);
                            int rz = Integer.parseInt(parts[2]);
                            worldRegionFiles.put(new Vector2i(rx, rz), p);
                        } catch (NumberFormatException ignore) {}
                    });
                }
            }

            Set<Vector2i> candidateRegions = new HashSet<>();
            Predicate<Vector2i> boundsFilter = mapConfig.getCellRenderBoundariesFilter(regionGrid, true);
            for (Vector2i r : worldRegionFiles.keySet()) {
                if (boundsFilter.test(r)) candidateRegions.add(r);
            }
            boolean hasDelta = (deltaHidden != Mask.NONE || deltaLowres != Mask.NONE);
            if (mapConfig.isCheckForRemovedRegions() || hasDelta) {
                boolean checkAll = mapConfig.isCheckForRemovedRegions();
                regionState.forEach((rx, rz, _) -> {
                    if (checkAll
                            || BmMap.isCellInDeltaMask(deltaHidden, rx, rz, regionGrid, 1)
                            || BmMap.isCellInDeltaMask(deltaLowres, rx, rz, regionGrid, 0)) {
                        candidateRegions.add(new Vector2i(rx, rz));
                    }
                });
            }

            // Sort by CellStorage cell locality
            List<Vector2i> sortedRegions = new ArrayList<>(candidateRegions);
            sortedRegions.sort((a, b) -> {
                int arx6 = a.getX() >> 6, brx6 = b.getX() >> 6;
                if (arx6 != brx6) return Integer.compare(arx6, brx6);
                int arz6 = a.getY() >> 6, brz6 = b.getY() >> 6;
                if (arz6 != brz6) return Integer.compare(arz6, brz6);
                int arx3 = a.getX() >> 3, brx3 = b.getX() >> 3;
                if (arx3 != brx3) return Integer.compare(arx3, brx3);
                int arz3 = a.getY() >> 3, brz3 = b.getY() >> 3;
                if (arz3 != brz3) return Integer.compare(arz3, brz3);
                int cx = Integer.compare(a.getX(), b.getX());
                return cx != 0 ? cx : Integer.compare(a.getY(), b.getY());
            });

            long keep3D = 0, renderNewOrUpgrade3D = 0, rerenderChanged3D = 0;
            long keep2D = 0, render2DOnly = 0, downgrade3Dto2D = 0;
            long unrenderToVoidFrom3D = 0, unrenderToVoidFrom2D = 0, skipVoid = 0;
            int scheduledRegions = 0, preExcludedRegions = 0;
            Mask effectiveLowresMask = mapConfig.getEffectiveLowresMask();
            byte[] headerBuf = new byte[8192];
            int[] chunkHashes = new int[1024];
            Map<Long, Boolean> tileChunksChanged = new HashMap<>(Math.max(16, sortedRegions.size() * 16));
            Set<Long> preExcludedTileSet = new HashSet<>();

            for (Vector2i region : sortedRegions) {
                Vector2i tileMin = regionGrid.getCellMin(region, tileGrid);
                Vector2i tileMax = regionGrid.getCellMax(region, tileGrid);
                boolean anyWork = false;
                for (int tx = tileMin.getX(); tx <= tileMax.getX() && !anyWork; tx++) {
                    for (int tz = tileMin.getY(); tz <= tileMax.getY(); tz++) {
                        Vector2i tile = new Vector2i(tx, tz);
                        TileState old = tileState.get(tx, tz).getState();
                        boolean wasH = (old == TileState.RENDERED || old == TileState.RENDERED_EDGE);
                        boolean wasL = (old == TileState.LOW_INHABITED_TIME_LOWRES);
                        boolean had = wasH || wasL;
                        boolean compHid = mapConfig.isTileCompletelyHidden(tile, tileGrid);
                        boolean hidChg = BmMap.isCellInDeltaMask(deltaHidden, tx, tz, tileGrid, 1);
                        boolean lrChg = BmMap.isCellInDeltaMask(deltaLowres, tx, tz, tileGrid, 0);
                        boolean w3 = !compHid && mapConfig.isCellHires(tx, tz, tileGrid);
                        boolean w2 = !compHid && !w3 && mapConfig.isCellLowresOnly(tx, tz, tileGrid);
                        if (w3 || w2 || had || (old == TileState.OUT_OF_BOUNDS && (hidChg || lrChg))) {
                            anyWork = true;
                            break;
                        }
                    }
                }
                if (!anyWork) {
                    preExcludedRegions++;
                    for (int tx = tileMin.getX(); tx <= tileMax.getX(); tx++) {
                        for (int tz = tileMin.getY(); tz <= tileMax.getY(); tz++) {
                            preExcludedTileSet.add((((long) tx) << 32) | (tz & 0xFFFFFFFFL));
                        }
                    }
                    continue;
                }

                scheduledRegions++;
                Arrays.fill(chunkHashes, 0);
                Path mcaPath = worldRegionFiles.get(region);
                if (mcaPath != null && Files.exists(mcaPath)) {
                    readMcaChunkTimestamps(mcaPath, headerBuf, chunkHashes);
                }

                int regionChunkMinX = region.getX() << 5;
                int regionChunkMinZ = region.getY() << 5;

                for (int tx = tileMin.getX(); tx <= tileMax.getX(); tx++) {
                    for (int tz = tileMin.getY(); tz <= tileMax.getY(); tz++) {
                        boolean chunksChanged = false;
                        int cMinX = tileGrid.getCellMinX(tx, chunkGrid), cMaxX = tileGrid.getCellMaxX(tx, chunkGrid);
                        int cMinZ = tileGrid.getCellMinY(tz, chunkGrid), cMaxZ = tileGrid.getCellMaxY(tz, chunkGrid);
                        outerChunk:
                        for (int cx = cMinX; cx <= cMaxX; cx++) {
                            for (int cz = cMinZ; cz <= cMaxZ; cz++) {
                                int dx = cx - regionChunkMinX, dz = cz - regionChunkMinZ;
                                if (dx >= 0 && dx < 32 && dz >= 0 && dz < 32) {
                                    if (chunkHashes[(dz << 5) | dx] != chunkState.get(cx, cz)) {
                                        chunksChanged = true;
                                        break outerChunk;
                                    }
                                }
                            }
                        }
                        long tileKey = (((long) tx) << 32) | (tz & 0xFFFFFFFFL);
                        tileChunksChanged.merge(tileKey, chunksChanged, Boolean::logicalOr);
                    }
                }
            }

            preExcludedTileSet.removeAll(tileChunksChanged.keySet());
            skipVoid += preExcludedTileSet.size();

            for (Map.Entry<Long, Boolean> te : tileChunksChanged.entrySet()) {
                long tileKey = te.getKey();
                int tx = (int) (tileKey >> 32);
                int tz = (int) tileKey;
                boolean chunksChanged = te.getValue();
                Vector2i tile = new Vector2i(tx, tz);
                TileState old = tileState.get(tx, tz).getState();
                boolean wasH = (old == TileState.RENDERED || old == TileState.RENDERED_EDGE);
                boolean forced = force.test(old);
                boolean hidChg = BmMap.isCellInDeltaMask(deltaHidden, tx, tz, tileGrid, 1);
                boolean lrChg = BmMap.isCellInDeltaMask(deltaLowres, tx, tz, tileGrid, 0);

                WorldRegionUpdateTask.ResolvedTilePlan plan = WorldRegionUpdateTask.resolveTilePlan(
                        mapConfig, effectiveLowresMask, tileGrid, tile, old,
                        forced, chunksChanged, hidChg, lrChg
                );
                switch (plan.mode()) {
                    case WorldRegionUpdateTask.MODE_NONE -> {
                        if (wasH) keep3D++;
                        else if (old == TileState.LOW_INHABITED_TIME_LOWRES) keep2D++;
                        else skipVoid++;
                    }
                    case WorldRegionUpdateTask.MODE_RENDER_3D -> {
                        if (wasH) rerenderChanged3D++;
                        else renderNewOrUpgrade3D++;
                    }
                    case WorldRegionUpdateTask.MODE_RENDER_2D_ONLY -> render2DOnly++;
                    case WorldRegionUpdateTask.MODE_FAST_DOWNGRADE_KEEP_2D -> downgrade3Dto2D++;
                    case WorldRegionUpdateTask.MODE_UNRENDER_VOID -> {
                        if (wasH) unrenderToVoidFrom3D++;
                        else unrenderToVoidFrom2D++;
                    }
                    default -> skipVoid++;
                }
            }

            double dtSec = (System.nanoTime() - t0) / 1e9;
            int tileSize = mapConfig.getHiresTileSize();
            double areaScale = (tileSize / 32.0) * (tileSize / 32.0);
            double hiresRate = (threads * 2.5) / areaScale;
            double topOnlyRate = (threads * 11.25) / areaScale;
            long total3DRenders = renderNewOrUpgrade3D + rerenderChanged3D;
            double estSec = total3DRenders / Math.max(0.1, hiresRate)
                    + render2DOnly / Math.max(0.1, topOnlyRate)
                    + (downgrade3Dto2D + unrenderToVoidFrom3D + unrenderToVoidFrom2D) * 0.002;

            System.out.printf("=== Dry-Run Plan: %s (%s) [0 files modified] ===%n", mapId, worldFolder);
            System.out.printf("Analysis Time: %.2f s (%d threads) | Strategy: %s | Mask Delta: hidden=%s, lowres=%s%n",
                    dtSec, threads,
                    force == TileUpdateStrategy.FORCE_ALL ? "FORCE_ALL (-f)"
                            : (force == TileUpdateStrategy.FORCE_EDGE ? "FORCE_EDGE (-e)" : "INCREMENTAL (-r)"),
                    deltaHidden != Mask.NONE ? "CHANGED" : "unchanged",
                    deltaLowres != Mask.NONE ? "CHANGED" : "unchanged");
            System.out.printf("Regions: %,d in world dir | %,d candidates -> %,d scheduled, %,d skipped%n",
                    worldRegionFiles.size(), sortedRegions.size(), scheduledRegions, preExcludedRegions);
            System.out.printf("Tile Plan (%dx%d tiles):%n", tileSize, tileSize);
            System.out.printf("  [3D Hires]    Keep unchanged : %,d%n", keep3D);
            System.out.printf("  [3D Hires]    Render new/upg : +%,d%n", renderNewOrUpgrade3D);
            System.out.printf("  [3D Hires]    Re-render chg  : %,d%n", rerenderChanged3D);
            System.out.printf("  [2D Lowres]   Keep unchanged : %,d%n", keep2D);
            System.out.printf("  [2D Lowres]   Render 2D-only : +%,d%n", render2DOnly);
            System.out.printf("  [Downgrade]   3D -> 2D-only  : %,d (deletes .bmt, keeps 2D)%n", downgrade3Dto2D);
            System.out.printf("  [Unrender]    Delete -> Void : %,d (from 3D: %,d, from 2D: %,d)%n",
                    unrenderToVoidFrom3D + unrenderToVoidFrom2D, unrenderToVoidFrom3D, unrenderToVoidFrom2D);
            System.out.printf("  [Void]        Skip excluded  : %,d%n", skipVoid);
            System.out.printf("Estimated Update ETA (%d threads): ~%s%n%n", threads, formatDurationSec(estSec));
        }
    }

    private static void readMcaChunkTimestamps(Path mcaPath, byte[] headerBuf, int[] chunkHashes) {
        try (FileChannel ch = FileChannel.open(mcaPath, StandardOpenOption.READ)) {
            if (ch.size() < 8192L) return;
            ByteBuffer bb = ByteBuffer.wrap(headerBuf, 0, 8192);
            long pos = 0;
            while (bb.hasRemaining()) {
                int n = ch.read(bb, pos);
                if (n < 0) return;
                pos += n;
            }
            for (int xz = 0; xz < 1024; xz++) {
                int sizeSectors = headerBuf[(xz << 2) + 3] & 0xFF;
                if (sizeSectors <= 0) continue;
                int o = 4096 + (xz << 2);
                chunkHashes[xz] = ((headerBuf[o] & 0xFF) << 24)
                        | ((headerBuf[o + 1] & 0xFF) << 16)
                        | ((headerBuf[o + 2] & 0xFF) << 8)
                        | (headerBuf[o + 3] & 0xFF);
            }
        } catch (IOException ignore) {}
    }

    private static Path resolveWorldDimensionDir(Path worldFolder, @Nullable Key configuredDimension) {
        Key dimension = configuredDimension;
        Path resolvedWorld = worldFolder.normalize();
        if (dimension == null) {
            if (resolvedWorld.endsWith("DIM-1")) {
                resolvedWorld = resolvedWorld.getParent();
                dimension = DataPack.DIMENSION_THE_NETHER;
            } else if (resolvedWorld.endsWith("DIM1")) {
                resolvedWorld = resolvedWorld.getParent();
                dimension = DataPack.DIMENSION_THE_END;
            } else if (resolvedWorld.getNameCount() > 3 &&
                    resolvedWorld.getName(resolvedWorld.getNameCount() - 3).toString().equals("dimensions")) {
                String ns = resolvedWorld.getName(resolvedWorld.getNameCount() - 2).toString();
                String val = resolvedWorld.getName(resolvedWorld.getNameCount() - 1).toString();
                resolvedWorld = resolvedWorld.subpath(0, resolvedWorld.getNameCount() - 3);
                dimension = new Key(ns, val);
            } else {
                dimension = DataPack.DIMENSION_OVERWORLD;
            }
        }
        return resolveDimensionFolder(resolvedWorld, dimension);
    }

    public void estimateMaps(BlueMapService blueMap, @Nullable String mapsToEstimate, int benchmarkSample)
            throws ConfigurationException, IOException, InterruptedException {
        Predicate<String> mapFilter = mapId -> true;
        if (mapsToEstimate != null) {
            Set<String> set = Set.of(mapsToEstimate.split(","));
            mapFilter = set::contains;
        }
        int threads = blueMap.getConfig().getCoreConfig().resolveRenderThreadCount();
        Grid chunkGrid = new Grid(16);

        for (Map.Entry<String, MapConfig> entry : blueMap.getConfig().getMapConfigs().entrySet()) {
            String mapId = entry.getKey();
            MapConfig mapConfig = entry.getValue();
            if (!mapFilter.test(mapId)) continue;
            mapConfig.checkLegacy();
            Path worldFolder = mapConfig.getWorld();
            if (worldFolder == null) continue;

            Key dimension = mapConfig.getDimension();
            Path resolvedWorld = worldFolder.normalize();
            if (dimension == null) {
                if (resolvedWorld.endsWith("DIM-1")) {
                    resolvedWorld = resolvedWorld.getParent();
                    dimension = DataPack.DIMENSION_THE_NETHER;
                } else if (resolvedWorld.endsWith("DIM1")) {
                    resolvedWorld = resolvedWorld.getParent();
                    dimension = DataPack.DIMENSION_THE_END;
                } else if (resolvedWorld.getNameCount() > 3 &&
                        resolvedWorld.getName(resolvedWorld.getNameCount() - 3).toString().equals("dimensions")) {
                    String ns = resolvedWorld.getName(resolvedWorld.getNameCount() - 2).toString();
                    String val = resolvedWorld.getName(resolvedWorld.getNameCount() - 1).toString();
                    resolvedWorld = resolvedWorld.subpath(0, resolvedWorld.getNameCount() - 3);
                    dimension = new Key(ns, val);
                } else {
                    dimension = DataPack.DIMENSION_OVERWORLD;
                }
            }

            Path dimDir = resolveDimensionFolder(resolvedWorld, dimension);
            Grid tileGrid = new Grid(mapConfig.getHiresTileSize(), 2);

            List<ActivityMask> customActivityMasks = new ArrayList<>(4);
            ActivityMask.collect(mapConfig.getHiresMask(), customActivityMasks);
            ActivityMask.collect(mapConfig.getLowresMask(), customActivityMasks);
            ActivityMask.collect(mapConfig.getHiddenMask(), customActivityMasks);

            long refMinInhabited = customActivityMasks.isEmpty() ? 6000L : customActivityMasks.getFirst().getMinInhabitedTime();
            int refRadius = customActivityMasks.isEmpty() ? 128 : customActivityMasks.getFirst().getRadius();
            Mask preScanFilter = mapConfig.getEffectiveAnyRenderMask();

            long[] lastEstLogNs = {System.nanoTime()};
            ActivityMaskScanner.ActivityScanReport rep = ActivityMaskScanner.scanForEstimate(
                    dimDir,
                    tileGrid,
                    chunkGrid,
                    preScanFilter,
                    mapConfig.getLowresTileSize(),
                    mapConfig.getLodCount(),
                    mapConfig.getLodFactor(),
                    refMinInhabited,
                    refRadius,
                    threads,
                    customActivityMasks,
                    (done, total) -> {
                        if (total <= 0) return;
                        long now = System.nanoTime();
                        synchronized (lastEstLogNs) {
                            if (now - lastEstLogNs[0] >= TimeUnit.SECONDS.toNanos(5)) {
                                lastEstLogNs[0] = now;
                                Logger.global.logInfo(String.format(
                                        "Scanning '%s' for estimate: %d / %d regions (%.1f%%)",
                                        mapId, done, total, (100.0 * done) / total
                                ));
                            }
                        }
                    }
            );

            // Benchmark sample (optional, isolated temp dir deleted in finally!)
            int tileSize = mapConfig.getHiresTileSize();
            double areaScale = (tileSize / 32.0) * (tileSize / 32.0);
            boolean measured = false;
            boolean lowresMeasured = false;
            double hiresRate = (Math.max(1, threads) * 2.5) / areaScale;
            double topOnlyRate = (Math.max(1, threads) * 11.25) / areaScale;
            double avgHiresBytes = areaScale * 3_200.0;
            double avgHiresDisk4k = Math.ceil(avgHiresBytes / 4096.0) * 4096.0;
            double lrAreaRatio = (mapConfig.getLowresTileSize() / 500.0) * (mapConfig.getLowresTileSize() / 500.0);
            LowresFormat estLrFmt = LowresFormat.PNG;
            StorageConfig estStCfg = blueMap.getConfig().getStorageConfigs().get(mapConfig.getStorage());
            if (estStCfg instanceof FileConfig fc) {
                estLrFmt = fc.getLowresFormat();
            }
            double baseLrBytes = estLrFmt.getId().toLowerCase().contains("webp") ? 72_000.0 : 115_000.0;
            double avgLowresBytes = baseLrBytes * lrAreaRatio;
            double avgLowresDisk4k = Math.ceil(avgLowresBytes / 4096.0) * 4096.0;
            int actualSample = 0;

            if (benchmarkSample > 0 && rep.fullHiresTiles > 0) {
                Path tempDir = Files.createTempDirectory("bluemap-bench-sample-");
                try {
                    ResourcePack resourcePack = blueMap.getOrLoadResourcePack();
                    WorldLoader worldLoader = mapConfig.getLoader();
                    List<Path> worldPacks = worldLoader.worldDataPacks(resolvedWorld, dimension);
                    DataPack dataPack = blueMap.loadDataPack(worldPacks);
                    World world = worldLoader.loadWorld(resolvedWorld, dimension, mapConfig.getDimensionType(), dataPack);

                    StorageConfig stCfg = blueMap.getConfig().getStorageConfigs().get(mapConfig.getStorage());
                    Compression comp = Compression.GZIP;
                    LowresFormat lrFmt = LowresFormat.PNG;
                    HiresFormat hrFmt = HiresFormat.BMT;
                    if (stCfg instanceof FileConfig fc) {
                        comp = fc.getCompression();
                        lrFmt = fc.getLowresFormat();
                        hrFmt = fc.getHiresFormat();
                    } else if (stCfg instanceof SQLConfig sc) {
                        comp = sc.getCompression();
                    }

                    FileMapStorage tempStorage = new FileMapStorage(tempDir.resolve(mapId), comp, false, lrFmt, hrFmt);
                    TextureGallery gallery = new TextureGallery();
                    gallery.put(resourcePack.getTextures());
                    HiresModelManager hmm = new HiresModelManager(world, tempStorage.hiresTiles(), resourcePack, gallery, mapConfig, tileGrid, hrFmt);
                    LowresTileManager ltm = new LowresTileManager(tempStorage, new Grid(mapConfig.getLowresTileSize()), mapConfig.getLodCount(), mapConfig.getLodFactor());

                    List<Vector2i> sampleTiles = rep.sampleHiresTiles(benchmarkSample, !customActivityMasks.isEmpty());
                    actualSample = sampleTiles.size();
                    int warmupCount = Math.min(threads * 2, Math.min(16, actualSample));

                    ExecutorService pool = Executors.newFixedThreadPool(Math.max(1, threads));
                    try {
                        // Warmup (untimed)
                        List<Future<?>> wf = new ArrayList<>(warmupCount);
                        for (int i = 0; i < warmupCount; i++) {
                            Vector2i tile = sampleTiles.get(i);
                            wf.add(pool.submit(() -> hmm.render(tile, ltm, true)));
                        }
                        for (Future<?> f : wf) awaitFuture(f);

                        // Timed hires sample
                        long tStart = System.nanoTime();
                        List<Future<?>> hf = new ArrayList<>(actualSample);
                        for (Vector2i tile : sampleTiles) {
                            hf.add(pool.submit(() -> hmm.render(tile, ltm, true)));
                        }
                        for (Future<?> f : hf) awaitFuture(f);
                        double hiresSec = Math.max(1e-6, (System.nanoTime() - tStart) / 1e9);
                        hiresRate = actualSample / hiresSec;

                        // Measure written hires bytes & 4K allocated size
                        Path hiresDir = tempDir.resolve(mapId).resolve("tiles").resolve("0");
                        long[] sumLogical = {0};
                        long[] sumDisk4k = {0};
                        long[] fileCnt = {0};
                        if (Files.isDirectory(hiresDir)) {
                            try (Stream<Path> walk = Files.walk(hiresDir)) {
                                walk.filter(Files::isRegularFile).forEach(p -> {
                                    try {
                                        long sz = Files.size(p);
                                        sumLogical[0] += sz;
                                        sumDisk4k[0] += sz > 0 ? ((sz + 4095L) / 4096L) * 4096L : 0L;
                                        fileCnt[0]++;
                                    } catch (IOException ignore) {}
                                });
                            }
                        }
                        if (fileCnt[0] > 0) {
                            avgHiresBytes = (double) sumLogical[0] / fileCnt[0];
                            avgHiresDisk4k = (double) sumDisk4k[0] / fileCnt[0];
                        }

                        // Timed top-only sample into isolated LowresTileManager to measure real lowres file sizes
                        int topSampleCount = Math.min(48, Math.max(16, actualSample));
                        Grid lrGrid = new Grid(mapConfig.getLowresTileSize());
                        List<Vector2i> topTiles = rep.sampleLowresCellTiles(tileGrid, lrGrid, 3, topSampleCount);
                        if (topTiles.isEmpty()) topTiles = rep.sampleHiresTiles(topSampleCount, false);
                        Path topDir = tempDir.resolve(mapId + "-top");
                        FileMapStorage topStorage = new FileMapStorage(topDir, comp, false, lrFmt, hrFmt);
                        LowresTileManager topLtm = new LowresTileManager(topStorage, lrGrid, mapConfig.getLodCount(), mapConfig.getLodFactor());
                        long tTopStart = System.nanoTime();
                        List<Future<?>> tf = new ArrayList<>(topTiles.size());
                        for (Vector2i tile : topTiles) {
                            tf.add(pool.submit(() -> hmm.render(tile, topLtm, false)));
                        }
                        for (Future<?> f : tf) awaitFuture(f);
                        double topSec = Math.max(1e-6, (System.nanoTime() - tTopStart) / 1e9);
                        topOnlyRate = topTiles.size() / topSec;
                        topLtm.save();

                        Path lrTilesDir = topDir.resolve("tiles");
                        long[] lrSumLog = {0};
                        long[] lrSum4k = {0};
                        long[] lrCnt = {0};
                        for (int lod = 1; lod <= mapConfig.getLodCount(); lod++) {
                            Path lodDir = lrTilesDir.resolve(String.valueOf(lod));
                            if (!Files.isDirectory(lodDir)) continue;
                            try (Stream<Path> walk = Files.walk(lodDir)) {
                                walk.filter(Files::isRegularFile).forEach(p -> {
                                    try {
                                        long sz = Files.size(p);
                                        lrSumLog[0] += sz;
                                        lrSum4k[0] += sz > 0 ? ((sz + 4095L) / 4096L) * 4096L : 0L;
                                        lrCnt[0]++;
                                    } catch (IOException ignore) {}
                                });
                            }
                        }
                        if (lrCnt[0] > 0) {
                            avgLowresBytes = (double) lrSumLog[0] / lrCnt[0];
                            avgLowresDisk4k = (double) lrSum4k[0] / lrCnt[0];
                            lowresMeasured = true;
                        }
                        measured = true;
                    } finally {
                        pool.shutdownNow();
                    }
                } finally {
                    try {
                        Files.walkFileTree(tempDir, DeletingPathVisitor.INSTANCE);
                    } catch (IOException ignore) {}
                }
            }

            // Evaluate exact configured hires-mask / lowres-mask / hidden-mask tile counts over populated tiles
            long[] cfgCounts = {0L, 0L}; // [0]=cfg3DTiles, [1]=cfg2DOnlyTiles
            Grid lowresGrid = new Grid(mapConfig.getLowresTileSize());
            int lodCount = Math.max(0, mapConfig.getLodCount());
            int lodFactor = mapConfig.getLodFactor();
            ActivityMaskScanner.RegionBitmap[] cfgLowresBitmaps = new ActivityMaskScanner.RegionBitmap[lodCount];
            for (int l = 0; l < lodCount; l++) cfgLowresBitmaps[l] = new ActivityMaskScanner.RegionBitmap();

            rep.getPopulatedHiresTiles().forEachChunk((tx, tz) -> {
                Vector2i t = new Vector2i(tx, tz);
                if (mapConfig.isTileCompletelyHidden(t, tileGrid)) return;
                boolean w3 = mapConfig.isCellHires(tx, tz, tileGrid);
                boolean w2 = !w3 && mapConfig.isCellLowresOnly(tx, tz, tileGrid);
                if (!w3 && !w2) return;
                if (w3) cfgCounts[0]++;
                else cfgCounts[1]++;
                if (lodCount > 0) {
                    int minBx = tileGrid.getCellMinX(tx), maxBx = tileGrid.getCellMaxX(tx);
                    int minBz = tileGrid.getCellMinY(tz), maxBz = tileGrid.getCellMaxY(tz);
                    int lx0 = lowresGrid.getCellX(minBx), lx1 = lowresGrid.getCellX(maxBx);
                    int lz0 = lowresGrid.getCellY(minBz), lz1 = lowresGrid.getCellY(maxBz);
                    for (int lx = lx0; lx <= lx1; lx++) {
                        for (int lz = lz0; lz <= lz1; lz++) {
                            cfgLowresBitmaps[0].set(lx, lz);
                            int plx = lx, plz = lz;
                            for (int l = 1; l < lodCount; l++) {
                                plx = Math.floorDiv(plx, lodFactor);
                                plz = Math.floorDiv(plz, lodFactor);
                                cfgLowresBitmaps[l].set(plx, plz);
                            }
                        }
                    }
                }
            });
            long cfgLowresFiles = 0;
            for (ActivityMaskScanner.RegionBitmap lb : cfgLowresBitmaps) cfgLowresFiles += lb.count();

            printEstimateReport(
                    mapId, worldFolder, rep, threads, tileSize, measured, lowresMeasured, actualSample,
                    hiresRate, topOnlyRate, avgHiresBytes, avgHiresDisk4k, avgLowresBytes, avgLowresDisk4k,
                    cfgCounts[0], cfgCounts[1], cfgLowresFiles
            );
        }
    }

    private static void awaitFuture(Future<?> f) throws InterruptedException {
        try {
            f.get();
        } catch (ExecutionException ex) {
            Logger.global.logDebug("Estimate sample task error: " + ex.getCause());
        }
    }

    private static Path resolveDimensionFolder(Path worldFolder, Key dimension) {
        String key = dimension.getFormatted();
        if ("minecraft:overworld".equals(key)) {
            Path modern = worldFolder.resolve("dimensions").resolve("minecraft").resolve("overworld");
            return Files.isDirectory(modern) ? modern : worldFolder;
        }
        if ("minecraft:the_nether".equals(key)) {
            Path modern = worldFolder.resolve("dimensions").resolve("minecraft").resolve("the_nether");
            return Files.isDirectory(modern) ? modern : worldFolder.resolve("DIM-1");
        }
        if ("minecraft:the_end".equals(key)) {
            Path modern = worldFolder.resolve("dimensions").resolve("minecraft").resolve("the_end");
            return Files.isDirectory(modern) ? modern : worldFolder.resolve("DIM1");
        }
        return worldFolder.resolve("dimensions").resolve(dimension.getNamespace()).resolve(dimension.getValue());
    }

    private static void printEstimateReport(
            String mapId,
            Path worldPath,
            ActivityMaskScanner.ActivityScanReport rep,
            int threads,
            int tileSize,
            boolean measured,
            boolean lowresMeasured,
            int sampleCount,
            double hiresRate,
            double topOnlyRate,
            double avgHiresBytes,
            double avgHiresDisk4k,
            double avgLowresBytes,
            double avgLowresDisk4k,
            long cfg3DTiles,
            long cfg2DOnlyTiles,
            long cfgLowresFiles
    ) {
        double preScanSec = rep.scanTimeMs / 1000.0;
        double activePct = rep.fullHiresTiles > 0 ? (100.0 * rep.activeHiresTiles / rep.fullHiresTiles) : 0.0;
        String minLabel = formatTicksShort(rep.minInhabitedTime);

        String regionsStr = (rep.totalDirRegionCount > rep.regionCount)
                ? String.format("%,d / %,d in dir", rep.regionCount, rep.totalDirRegionCount)
                : String.format("%,d", rep.regionCount);
        System.out.printf("=== Estimate: %s (%s) ===%n", mapId, worldPath);
        System.out.printf("Regions: %s | Populated Chunks: %,d | Full Hires Tiles (%dx%d): %,d | Lowres Tiles: %,d (active-only: %,d)%n",
                regionsStr, rep.populatedChunkCount, tileSize, tileSize, rep.fullHiresTiles, rep.lowresTiles, rep.activeLowresTiles);
        System.out.printf("Pre-Scan Time: %.2f s (%d threads, availableProcessors=%d)%n",
                preScanSec, threads, Runtime.getRuntime().availableProcessors());
        if (measured) {
            System.out.printf("[Benchmark Sample: %,d hires tiles @ %.1f tiles/s (top-only: %.1f tiles/s) | avg %.1f KiB/hires (%.1f KiB 4K) | avg %.1f KiB/lowres (%s)]%n",
                    sampleCount, hiresRate, topOnlyRate, avgHiresBytes / 1024.0, avgHiresDisk4k / 1024.0,
                    avgLowresBytes / 1024.0, lowresMeasured ? "measured" : "empirical");
        }
        System.out.println();
        System.out.printf("[Current Activity Config: min-inhabited-time=%d (%s), radius=%d]%n",
                rep.minInhabitedTime, minLabel, rep.radiusBlocks);
        System.out.printf("Seed Chunks: %,d (inhabited: %,d | poi: %,d | player-be: %,d)%n",
                rep.totalSeedChunks, rep.inhabitedSeeds, rep.poiSeeds, rep.playerBeSeeds);
        System.out.printf("Active Hires Tiles: %,d / %,d (%.1f%%)%n",
                rep.activeHiresTiles, rep.fullHiresTiles, activePct);
        System.out.println();
        System.out.println("[Threshold Preview (% of Hires Tiles) @ R=64 / R=128 / R=256]");
        for (int ti = 0; ti < ActivityMaskScanner.PREVIEW_THRESHOLDS.length; ti++) {
            System.out.printf("  >= %-5d (%-3s): %5.1f%% / %5.1f%% / %5.1f%%%n",
                    ActivityMaskScanner.PREVIEW_THRESHOLDS[ti],
                    ActivityMaskScanner.PREVIEW_LABELS[ti],
                    rep.previewPct[ti][0],
                    rep.previewPct[ti][1],
                    rep.previewPct[ti][2]);
        }
        System.out.println();
        String src = measured ? "measured" : "empirical";
        long maskedTiles = Math.max(0L, rep.fullHiresTiles - rep.activeHiresTiles);
        double avgActiveLowresBytes = avgLowresBytes * rep.activeLowresFillRatio;
        double avgActiveLowresDisk4k = avgActiveLowresBytes > 0 ? Math.ceil(avgActiveLowresBytes / 4096.0) * 4096.0 : 0.0;

        double fullLog = rep.fullHiresTiles * avgHiresBytes + rep.lowresTiles * avgLowresBytes;
        double full4k = rep.fullHiresTiles * avgHiresDisk4k + rep.lowresTiles * avgLowresDisk4k;
        double fullEta = rep.fullHiresTiles / Math.max(0.1, hiresRate);

        double actVoidLog = rep.activeHiresTiles * avgHiresBytes + rep.activeLowresTiles * avgActiveLowresBytes;
        double actVoid4k = rep.activeHiresTiles * avgHiresDisk4k + rep.activeLowresTiles * avgActiveLowresDisk4k;
        double actVoidEta = preScanSec + rep.activeHiresTiles / Math.max(0.1, hiresRate);

        double actFillLog = rep.activeHiresTiles * avgHiresBytes + rep.lowresTiles * avgLowresBytes;
        double actFill4k = rep.activeHiresTiles * avgHiresDisk4k + rep.lowresTiles * avgLowresDisk4k;
        double actFillEta = actVoidEta + maskedTiles / Math.max(0.1, topOnlyRate);

        double cfgFillRatio = (rep.fullHiresTiles > 0 && cfgLowresFiles > 0)
                ? Math.clamp(((double) (cfg3DTiles + cfg2DOnlyTiles) / Math.max(1.0, (double) rep.fullHiresTiles))
                        * ((double) Math.max(1L, rep.lowresTiles) / (double) cfgLowresFiles), 0.1, 1.0)
                : 1.0;
        double cfgAvgLrBytes = avgLowresBytes * cfgFillRatio;
        double cfgAvgLr4k = cfgAvgLrBytes > 0 ? Math.ceil(cfgAvgLrBytes / 4096.0) * 4096.0 : 0.0;
        double cfgLog = cfg3DTiles * avgHiresBytes + cfgLowresFiles * cfgAvgLrBytes;
        double cfg4k = cfg3DTiles * avgHiresDisk4k + cfgLowresFiles * cfgAvgLr4k;
        double cfgEta = (cfg3DTiles < rep.fullHiresTiles ? preScanSec : 0.0)
                + cfg3DTiles / Math.max(0.1, hiresRate)
                + cfg2DOnlyTiles / Math.max(0.1, topOnlyRate);

        System.out.printf("[Estimated Storage & Render Time (%d threads, %s)]%n", threads, src);
        System.out.printf("  * Configured (3D: %,d, 2D-only: %,d) : ~%s logical (~%s on 4K disk) | ~%,d files | ETA ~%s%n",
                cfg3DTiles, cfg2DOnlyTiles, formatBytes(cfgLog), formatBytes(cfg4k),
                cfg3DTiles + cfgLowresFiles, formatDurationSec(cfgEta));
        System.out.printf("  1. Full 3D (hires-mask: [all])        : ~%s logical (~%s on 4K disk) | ~%,d files | ETA ~%s%n",
                formatBytes(fullLog), formatBytes(full4k), rep.fullHiresTiles + rep.lowresTiles, formatDurationSec(fullEta));
        System.out.printf("  2. Activity Only (lowres-mask: [])    : ~%s logical (~%s on 4K disk) | ~%,d files | ETA ~%s%n",
                formatBytes(actVoidLog), formatBytes(actVoid4k), rep.activeHiresTiles + rep.activeLowresTiles, formatDurationSec(actVoidEta));
        System.out.printf("  3. Activity + 2D Fill (lowres: [all]) : ~%s logical (~%s on 4K disk) | ~%,d files | ETA ~%s%n",
                formatBytes(actFillLog), formatBytes(actFill4k), rep.activeHiresTiles + rep.lowresTiles, formatDurationSec(actFillEta));
    }

    private static String formatBytes(double b) {
        if (b >= 1024.0 * 1024.0 * 1024.0) return String.format("%.2f GiB", b / (1024.0 * 1024.0 * 1024.0));
        if (b >= 1024.0 * 1024.0) return String.format("%.2f MiB", b / (1024.0 * 1024.0));
        if (b >= 1024.0) return String.format("%.1f KiB", b / 1024.0);
        return String.format("%.0f B", b);
    }

    private static String formatDurationSec(double sec) {
        long s = Math.max(0L, Math.round(sec));
        long h = s / 3600;
        long m = (s % 3600) / 60;
        long rem = s % 60;
        if (h > 0) return String.format("%dh %dm %ds", h, m, rem);
        if (m > 0) return String.format("%dm %ds", m, rem);
        return String.format("%ds", rem);
    }

    private static String formatTicksShort(long ticks) {
        if (ticks >= 72000 && ticks % 72000 == 0) return (ticks / 72000) + "h";
        if (ticks >= 1200 && ticks % 1200 == 0) return (ticks / 1200) + "m";
        return String.format("%.1fs", ticks / 20.0);
    }

    private static String getCliCommand() {
        String filename = "bluemap-cli.jar";
        try {
            if (System.getenv("BLUEMAP_COMMAND") != null) {
                return System.getenv("BLUEMAP_COMMAND");
            }

            Path file = Path.of(BlueMapCLI.class.getProtectionDomain()
                    .getCodeSource()
                    .getLocation()
                    .toURI());

            if (Files.isRegularFile(file)) {
                try {
                    filename = "." + file.getFileSystem().getSeparator() +
                            Path.of("").toRealPath().relativize(file.toRealPath());
                } catch (IllegalArgumentException ex) {
                    filename = file.toAbsolutePath().toString();
                }
            }
        } catch (Exception ignore) {}
        return "java -jar " + filename;
    }

    private static void printVersion() {
        System.out.printf("%s\n%s\n", BlueMap.VERSION, BlueMap.GIT_HASH);
    }
}
