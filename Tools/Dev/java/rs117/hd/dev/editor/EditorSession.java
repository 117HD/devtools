package rs117.hd.dev.editor;

import java.awt.Canvas;
import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import javax.swing.JWindow;
import javax.swing.SwingUtilities;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.WorldView;
import rs117.hd.dev.sceneloader.scene.BuiltScene;
import rs117.hd.dev.sceneloader.scene.Definitions;
import rs117.hd.dev.sceneloader.scene.SceneBuilder;
import rs117.hd.dev.sceneloader.standalone.HdRuntime;
import rs117.hd.dev.sceneloader.standalone.HdSettings;
import rs117.hd.dev.sceneloader.standalone.Textures;

/** Owns the standalone editor's cache and OpenGL context for the lifetime of its window. */
@Slf4j
public final class EditorSession implements AutoCloseable {
	public static final long PREVIEW_FRAME_NANOS = TimeUnit.SECONDS.toNanos(1) / 50;

	public static long nextPreviewFrame(long previousDeadline, long frameStarted) {
		// Keep the cadence through minor sleep overruns and reset after a missed frame.
		long late = frameStarted - previousDeadline;
		return (previousDeadline != 0 && late >= 0 && late < PREVIEW_FRAME_NANOS ? previousDeadline : frameStarted)
			+ PREVIEW_FRAME_NANOS;
	}

	public static long awaitPreviewFrame(long previousDeadline, long frameStarted) throws InterruptedException {
		long deadline = nextPreviewFrame(previousDeadline, frameStarted);
		TimeUnit.NANOSECONDS.sleep(deadline - System.nanoTime());
		return deadline;
	}

	private final Canvas canvas = new Canvas();
	private final JWindow renderHost = new JWindow();
	private final CompletableFuture<Preview> preview = new CompletableFuture<>();
	private final Thread worker;
	private Definitions definitions;
	private Textures textures;
	private volatile HdSettings settings;
	private volatile CacheModels.Index modelCatalog;
	private volatile int renderWidth = 640;
	private volatile int renderHeight = 560;

	@FunctionalInterface
	public interface Preview {
		void run(HdRuntime runtime, BuiltScene scene) throws InterruptedException;
	}

	EditorSession(Consumer<String> progress, Consumer<EditorSession> onReady, Consumer<Exception> onFailure) {
		canvas.setIgnoreRepaint(true);
		renderHost.setFocusableWindowState(false);
		renderHost.add(canvas);
		renderHost.setBounds(-renderWidth, -renderHeight, renderWidth, renderHeight);
		renderHost.setOpacity(0f);
		renderHost.setVisible(true);
		worker = new Thread(() -> run(progress, onReady, onFailure), "117HD editor renderer");
		worker.start();
	}

	void resizeRenderHost(int width, int height) {
		width = Math.max(1, width);
		height = Math.max(1, height);
		if (renderWidth == width && renderHeight == height)
			return;
		renderWidth = width;
		renderHeight = height;
		int newWidth = width, newHeight = height;
		SwingUtilities.invokeLater(() -> {
			if (renderHost.isDisplayable()) {
				renderHost.setBounds(-renderWidth, -renderHeight, renderWidth, renderHeight);
				renderHost.setSize(newWidth, newHeight);
				canvas.setSize(newWidth, newHeight);
			}
		});
	}

	public int[] vanillaTexturePixels(int textureId) {
		return textures.get(textureId, 1.0);
	}

	public CacheModels.Index modelCatalog() {
		return modelCatalog;
	}

	public HdSettings settings() {
		return settings;
	}

	/** Rebuilds the shared catalog on the thread that owns the cache. */
	public CacheModels.Index refreshModelCatalog(HdRuntime runtime) throws IOException {
		if (Thread.currentThread() != worker)
			throw new IllegalStateException("Cache refresh must run on the editor renderer thread");
		try (var gamevals = runtime.openGamevals()) {
			modelCatalog = CacheModels.index(definitions, gamevals);
			return modelCatalog;
		}
	}

	public net.runelite.cache.region.Location findObjectPlacement(int id, java.util.function.BooleanSupplier active) {
		return definitions.findObjectPlacement(id, active);
	}

	public net.runelite.cache.region.Position findWaterPlacement(String name, HdRuntime runtime,
		java.util.function.BooleanSupplier active) {
		return definitions.findWaterPlacement(name, runtime.tileOverrides(), runtime.terrain(), active);
	}

	BuiltScene loadPreviewScene(int x, int y, java.util.function.Predicate<net.runelite.cache.region.Location> objects) throws IOException {
		return new SceneBuilder(definitions).buildPreview(x, y, WorldView.TOPLEVEL, objects);
	}

	java.util.Map<Integer, Integer> varbitMaximums() throws IOException {
		var store = definitions.getStore();
		var configs = store.getIndex(net.runelite.cache.IndexType.CONFIGS);
		var archive = configs.getArchive(net.runelite.cache.ConfigType.VARBIT.getId());
		if (archive == null)
			return java.util.Map.of();
		var files = archive.getFiles(store.getStorage().loadArchive(archive));
		var loader = new net.runelite.cache.definitions.loaders.VarbitLoader();
		var ranges = new java.util.HashMap<Integer, Integer>();
		for (var file : files.getFiles()) {
			var def = loader.load(file.getFileId(), file.getContents());
			int bits = def.getMostSignificantBit() - def.getLeastSignificantBit() + 1;
			ranges.put(def.getId(), (int) ((1L << Math.max(0, Math.min(bits, 31))) - 1));
		}
		return ranges;
	}

	public void clearPreviewCaches() {
		definitions.clearPreviewCaches();
	}

	void attachPreview(Preview task) {
		preview.complete(task);
	}

	@Override public void close() {
		worker.interrupt();
	}

	private void run(Consumer<String> progress, Consumer<EditorSession> onReady, Consumer<Exception> onFailure) {
		try {
			step(progress, "Opening the game cache");
			String cache = System.getProperty("rlhd.editor-cache");
			try (var opened = new Definitions(cache == null ? Definitions.findDefaultCache() : Path.of(cache), true)) {
				definitions = opened;
				settings = new HdSettings();
				settings.set("daylightCycle", "DAY");
				settings.set("shadowMode", "OFF");
				settings.set("hideUnrelatedAreas", "false");
				textures = new Textures(opened);
				var runtime = new HdRuntime(canvas, opened, textures, settings);
				try {
					step(progress, "Starting the 117 HD renderer");
					runtime.setPreviewSky(0x2C2C2C);
					runtime.start();
					var scene = new BuiltScene(3200, 3200, WorldView.TOPLEVEL, new int[0]);
					runtime.setScene(scene);

					step(progress, "Warming up the preview");
					warmUp(runtime);

					step(progress, "Indexing NPCs, objects and graphics");
					refreshModelCatalog(runtime);
					step(progress, "Opening the editor");
					SwingUtilities.invokeLater(() -> {
						try {
							onReady.accept(this);
						} catch (RuntimeException e) {
							close();
							onFailure.accept(e);
						}
					});
					preview.get().run(runtime, scene);
				} finally {
					Thread.interrupted();
					runtime.stop();
				}
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		} catch (Exception e) {
			log.error("Could not start the standalone editor", e);
			SwingUtilities.invokeLater(() -> onFailure.accept(e));
		} finally {
			SwingUtilities.invokeLater(renderHost::dispose);
		}
	}

	private static void warmUp(HdRuntime runtime) throws IOException, InterruptedException {
		long deadline = System.nanoTime() + 30_000_000_000L;
		float[] camera = {52 * 128f + 200, -140, 52 * 128f - 200};
		int readyFrames = 0;
		while (readyFrames < 2) {
			runtime.frameModelPreview(camera, .55f, .30f);
			if (runtime.getPlugin().isPluginStopPending())
				throw new IOException("The 117 HD renderer stopped during startup");
			if (runtime.isReady())
				readyFrames++;
			else if (System.nanoTime() >= deadline)
				throw new IOException("Timed out waiting for the 117 HD renderer");
			Thread.sleep(8);
		}
	}

	private static void step(Consumer<String> progress, String message) {
		SwingUtilities.invokeLater(() -> progress.accept(message));
	}
}
