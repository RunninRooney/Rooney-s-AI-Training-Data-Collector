package com.rooneysai.datacollector;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.ScreenshotRecorder;
import net.minecraft.client.texture.NativeImage;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.entity.Entity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.tag.FluidTags;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.EntityHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.biome.Biome;

import java.io.*;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.screen.ingame.GenericContainerScreen;
import net.minecraft.client.gui.screen.ingame.CraftingScreen;
import net.minecraft.client.gui.screen.ingame.FurnaceScreen;

public class RooneysAIDataCollectorClient implements ClientModInitializer {

	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	private static final MinecraftClient client = MinecraftClient.getInstance();
	private static final String SESSION_DATA_DIR = "aidata";
	private static String currentSessionId;

	// Server configuration
	private static final String PUBLIC_SERVER_HOST = "data.fynnch.live";
	private static final String LOCAL_SERVER_HOST = "192.168.0.129";
	private static final int SERVER_PORT = 12345;

	private float lastPlayerHealth = -1;
	private boolean wasAlive = false;
	private Map<String, Integer> lastInventory = new HashMap<>();

	private long lastTimeOfDay = -1;
	private String lastBiome = null;
	private int lastPlayerFood = -1;
	private Screen lastScreen = null;

	private ItemStack lastHeldItem = ItemStack.EMPTY;

	private int screenshotTimer = 0;

	private final List<Map<String, Object>> tickSnapshots = new ArrayList<>();
	private static final int SNAPSHOTS_PER_FILE = 100;

	private final ScheduledExecutorService uploaderExecutor = Executors.newScheduledThreadPool(1);

	private double lastPitch = 0;
	private double lastYaw = 0;

	private Map<UUID, String> mobTracker = new HashMap<>();
	private boolean wasSleeping = false;

	// New variables for additional events
	private String lastBlockUnderfoot = null;
	private boolean wasSprinting = false;
	private boolean wasSneaking = false;
	private boolean wasOnFire = false;
	private boolean wasDrowning = false;

	@Override
	public void onInitializeClient() {
		System.out.println("AI Data Collector Mod Initialized!");
		currentSessionId = UUID.randomUUID().toString();

		ClientTickEvents.END_CLIENT_TICK.register(this::onClientTick);
		System.out.println("Registered client tick event listener for continuous data collection.");

		uploaderExecutor.scheduleAtFixedRate(this::uploadSavedData, 30, 30, TimeUnit.SECONDS);
		System.out.println("Scheduled data upload to run every 30 seconds.");
	}

	private void onClientTick(MinecraftClient client) {
		if (client.player != null && client.world != null) {
			long currentTime = System.currentTimeMillis();

			Map<String, Object> snapshot = collectGameDataSnapshot(currentTime);
			tickSnapshots.add(snapshot);

			if (tickSnapshots.size() >= SNAPSHOTS_PER_FILE) {
				saveTickSnapshotsLocally(tickSnapshots, currentTime);
				tickSnapshots.clear();
			}

			screenshotTimer++;
			if (screenshotTimer >= 20) {
				takeAndSaveScreenshot(currentTime);
				screenshotTimer = 0;
			}
		}
	}

	private Map<String, Object> collectGameDataSnapshot(long timestamp) {
		ClientPlayerEntity player = client.player;
		ClientWorld world = client.world;
		if (player == null || world == null) {
			return new HashMap<>();
		}

		Map<String, Object> data = new HashMap<>();
		data.put("timestamp", timestamp);

		String event = null;

		// Player health, damage, and death event detection
		float currentPlayerHealth = player.getHealth();
		boolean isAlive = player.isAlive();
		if (lastPlayerHealth != -1) {
			if (currentPlayerHealth < lastPlayerHealth) {
				event = "player_took_damage";
				data.put("health_change", lastPlayerHealth - currentPlayerHealth);
			} else if (currentPlayerHealth > lastPlayerHealth) {
				event = "player_healed";
				data.put("health_change", currentPlayerHealth - lastPlayerHealth);
			}
		}

		if (wasAlive && !isAlive) {
			event = "player_died";
		}
		wasAlive = isAlive;
		lastPlayerHealth = currentPlayerHealth;

		// Detailed Vitals and Environmental States
		boolean isOnFire = player.isOnFire();
		if (!wasOnFire && isOnFire) {
			event = "player_started_on_fire";
		}
		wasOnFire = isOnFire;

		boolean isDrowning = player.isSubmergedIn(FluidTags.WATER) && player.getAir() < player.getMaxAir();
		if (!wasDrowning && isDrowning) {
			event = "player_started_drowning";
		}
		wasDrowning = isDrowning;

		boolean inLava = player.isInLava();
		if (inLava) {
			data.put("is_in_lava", true);
		} else {
			data.put("is_in_lava", false);
		}

		boolean inWater = player.isSubmergedIn(FluidTags.WATER);
		if (inWater) {
			data.put("is_in_water", true);
		} else {
			data.put("is_in_water", false);
		}

		// Movement Events
		boolean isSprinting = player.isSprinting();
		if (!wasSprinting && isSprinting) {
			event = "started_sprinting";
		} else if (wasSprinting && !isSprinting) {
			event = "stopped_sprinting";
		}
		wasSprinting = isSprinting;

		boolean isSneaking = player.isSneaking();
		if (!wasSneaking && isSneaking) {
			event = "started_sneaking";
		} else if (wasSneaking && !isSneaking) {
			event = "stopped_sneaking";
		}
		wasSneaking = isSneaking;

		// Mob kill detection
		Map<UUID, String> currentMobs = new HashMap<>();
		int searchRadius = 32;
		Box searchBox = player.getBoundingBox().expand(searchRadius);
		for (Entity entity : world.getOtherEntities(player, searchBox)) {
			if (entity instanceof LivingEntity) {
				LivingEntity livingEntity = (LivingEntity) entity;
				currentMobs.put(livingEntity.getUuid(), livingEntity.getType().toString());
			}
		}
		for (Map.Entry<UUID, String> entry : mobTracker.entrySet()) {
			UUID mobId = entry.getKey();
			String mobType = entry.getValue();
			if (!currentMobs.containsKey(mobId)) {
				event = "mob_killed:" + mobType.toLowerCase();
				break;
			}
		}
		mobTracker = currentMobs;

		// Player attack event
		HitResult crosshairTarget = client.crosshairTarget;
		if (client.options.attackKey.isPressed() && crosshairTarget != null && crosshairTarget.getType() == HitResult.Type.ENTITY) {
			EntityHitResult entityHit = (EntityHitResult) crosshairTarget;
			Entity targetedEntity = entityHit.getEntity();
			if (targetedEntity instanceof LivingEntity) {
				event = "player_attacked_entity:" + targetedEntity.getType().toString().toLowerCase();
			}
		}


		// Block collection, crafting and placing event detection
		Map<String, Integer> currentInventory = new HashMap<>();
		PlayerInventory inventory = player.getInventory();
		for (int i = 0; i < inventory.size(); i++) {
			ItemStack stack = inventory.getStack(i);
			if (!stack.isEmpty()) {
				currentInventory.put(stack.getItem().toString(), stack.getCount());
			}
		}
		for (Map.Entry<String, Integer> entry : currentInventory.entrySet()) {
			String itemId = entry.getKey();
			int currentCount = entry.getValue();
			int lastCount = lastInventory.getOrDefault(itemId, 0);

			if (currentCount > lastCount) {
				event = "block_collected:" + itemId;
			} else if (currentCount < lastCount) {
				event = "block_placed:" + itemId;
			}
		}
		lastInventory = currentInventory;

		// Hunger events
		int currentPlayerFood = player.getHungerManager().getFoodLevel();
		if (lastPlayerFood != -1) {
			if (currentPlayerFood < lastPlayerFood) {
				if (currentPlayerFood <= 10) {
					event = "hunger_low";
				}
				data.put("hunger_change", lastPlayerFood - currentPlayerFood);
			} else if (currentPlayerFood > lastPlayerFood) {
				event = "player_ate";
				data.put("hunger_change", currentPlayerFood - lastPlayerFood);
			}
		}
		lastPlayerFood = currentPlayerFood;

		// Environmental events
		long currentTimeOfDay = world.getTimeOfDay();
		if (lastTimeOfDay != -1) {
			if (currentTimeOfDay > 13000 && lastTimeOfDay <= 13000) {
				event = "night_begins";
			}
			if (currentTimeOfDay < 1000 && lastTimeOfDay >= 1000) {
				event = "day_begins";
			}
		}
		lastTimeOfDay = currentTimeOfDay;

		String currentBiome = world.getBiome(player.getBlockPos()).value().toString();
		if (lastBiome != null && !lastBiome.equals(currentBiome)) {
			event = "entered_biome:" + currentBiome.toLowerCase();
		}
		lastBiome = currentBiome;

		// Block Underfoot
		String currentBlockUnderfoot = world.getBlockState(player.getBlockPos().down()).getBlock().toString();
		if (lastBlockUnderfoot != null && !lastBlockUnderfoot.equals(currentBlockUnderfoot)) {
			event = "stepped_on:" + currentBlockUnderfoot;
		}
		lastBlockUnderfoot = currentBlockUnderfoot;


		// Tool durability event
		ItemStack heldItem = player.getMainHandStack();
		if (!heldItem.isEmpty() && heldItem.isDamageable()) {
			double durabilityPercent = (double) (heldItem.getMaxDamage() - heldItem.getDamage()) / heldItem.getMaxDamage();
			if (durabilityPercent <= 0.10) {
				event = "tool_low_durability:" + heldItem.getItem().toString();
			}
			data.put("held_item_durability", heldItem.getMaxDamage() - heldItem.getDamage());
			data.put("held_item_max_durability", heldItem.getMaxDamage());
		}

		// GUI and sleeping events
		Screen currentScreen = client.currentScreen;
		if (lastScreen == null && currentScreen != null) {
			if (currentScreen instanceof GenericContainerScreen) {
				event = "opened_chest_gui";
			} else if (currentScreen instanceof CraftingScreen) {
				event = "opened_crafting_gui";
			} else if (currentScreen instanceof FurnaceScreen) {
				event = "opened_furnace_gui";
			} else {
				event = "opened_gui:" + currentScreen.getClass().getName();
			}
		}
		lastScreen = currentScreen;

		boolean isSleeping = player.isSleeping();
		if (!wasSleeping && isSleeping) {
			event = "player_sleeping";
		}
		wasSleeping = isSleeping;

		// Dangerous area trigger based on light level and time
		int lightLevel = world.getLightLevel(player.getBlockPos());
		data.put("light_level", lightLevel);
		if (currentTimeOfDay > 13000 && lightLevel < 8) {
			event = "entered_dangerous_area";
		}

		if (event != null) {
			data.put("event", event);
		}

		Map<String, Double> playerPos = new HashMap<>();
		playerPos.put("x", player.getX());
		playerPos.put("y", player.getY());
		playerPos.put("z", player.getZ());
		data.put("player_pos", playerPos);
		data.put("player_pitch", player.getPitch());
		data.put("player_yaw", player.getYaw());

		data.put("player_health", player.getHealth());
		data.put("player_food", player.getHungerManager().getFoodLevel());
		data.put("is_on_ground", player.isOnGround());
		data.put("is_swimming", player.isSwimming());
		data.put("is_sprinting", player.isSprinting());
		data.put("is_sneaking", player.isSneaking());

		data.put("held_item", player.getMainHandStack().getItem().toString());
		List<Map<String, Object>> inventoryList = new ArrayList<>();
		for (int i = 0; i < inventory.size(); i++) {
			ItemStack stack = inventory.getStack(i);
			if (!stack.isEmpty()) {
				Map<String, Object> itemData = new HashMap<>();
				itemData.put("id", stack.getItem().toString());
				itemData.put("count", stack.getCount());
				itemData.put("slot", i);
				inventoryList.add(itemData);
			}
		}
		data.put("inventory", inventoryList);

		BlockPos playerPosBlock = player.getBlockPos();
		Biome biome = world.getBiome(playerPosBlock).value();
		data.put("current_biome", biome.toString());
		data.put("is_raining", world.isRaining());
		data.put("is_thundering", world.isThundering());
		data.put("time_of_day", world.getTimeOfDay());

		List<String> pressedKeys = new ArrayList<>();

		KeyBinding[] keysToTrack = {
				client.options.forwardKey, client.options.backKey, client.options.leftKey,
				client.options.rightKey, client.options.jumpKey, client.options.sneakKey,
				client.options.sprintKey, client.options.dropKey, client.options.inventoryKey,
				client.options.swapHandsKey
		};

		for (KeyBinding key : keysToTrack) {
			if (key.isPressed()) {
				pressedKeys.add(key.getTranslationKey());
			}
		}

		if (client.options.attackKey.isPressed()) {
			pressedKeys.add("key.mouse.left");
		}
		if (client.options.useKey.isPressed()) {
			pressedKeys.add("key.mouse.right");
		}

		data.put("player_inputs", pressedKeys);

		double currentPitch = client.player.getPitch();
		double currentYaw = client.player.getYaw();
		data.put("mouse_delta_pitch", currentPitch - lastPitch);
		data.put("mouse_delta_yaw", currentYaw - lastYaw);
		lastPitch = currentPitch;
		lastYaw = currentYaw;

		if (crosshairTarget != null) {
			Map<String, Object> targetedData = new HashMap<>();
			Vec3d playerPosVec = player.getPos();
			if (crosshairTarget.getType() == HitResult.Type.BLOCK) {
				BlockHitResult blockHit = (BlockHitResult) crosshairTarget;
				BlockPos targetedBlockPos = blockHit.getBlockPos();
				targetedData.put("type", "block");
				targetedData.put("id", client.world.getBlockState(targetedBlockPos).getBlock().toString());
				targetedData.put("pos", new int[]{targetedBlockPos.getX(), targetedBlockPos.getY(), targetedBlockPos.getZ()});
				targetedData.put("distance", playerPosVec.distanceTo(Vec3d.ofCenter(targetedBlockPos)));
			} else if (crosshairTarget.getType() == HitResult.Type.ENTITY) {
				EntityHitResult entityHit = (EntityHitResult) crosshairTarget;
				Entity targetedEntity = entityHit.getEntity();
				targetedData.put("type", "entity");
				targetedData.put("id", targetedEntity.getType().toString());
				targetedData.put("pos", new double[]{targetedEntity.getX(), targetedEntity.getY(), targetedEntity.getZ()});
				targetedData.put("distance", playerPosVec.distanceTo(targetedEntity.getPos()));
				if (targetedEntity instanceof LivingEntity) {
					targetedData.put("health", ((LivingEntity) targetedEntity).getHealth());
				}
			}
			data.put("crosshair_target", targetedData);
		} else {
			data.put("crosshair_target", "null");
		}

		List<Map<String, Object>> nearbyEntities = new ArrayList<>();
		for (Entity entity : world.getOtherEntities(player, searchBox)) {
			Map<String, Object> entityData = new HashMap<>();
			entityData.put("id", entity.getType().toString());
			entityData.put("pos", new double[]{entity.getX(), entity.getY(), entity.getZ()});
			if (entity instanceof LivingEntity) {
				entityData.put("health", ((LivingEntity) entity).getHealth());
			}
			nearbyEntities.add(entityData);
		}
		data.put("nearby_entities", nearbyEntities);

		return data;
	}

	private void saveTickSnapshotsLocally(List<Map<String, Object>> snapshots, long timestamp) {
		if (currentSessionId == null) {
			System.err.println("[DataCollector] Session ID is null, cannot save data.");
			return;
		}

		File sessionDir = new File(SESSION_DATA_DIR, currentSessionId);
		if (!sessionDir.exists()) {
			if (sessionDir.mkdirs()) {
				System.out.println("[DataCollector] Created session directory: " + sessionDir.getAbsolutePath());
			} else {
				System.err.println("[DataCollector] Failed to create session directory: " + sessionDir.getAbsolutePath());
				return;
			}
		}

		File jsonFile = new File(sessionDir, "continuous_data_" + timestamp + ".json");
		try (FileOutputStream fos = new FileOutputStream(jsonFile)) {
			String jsonData = GSON.toJson(snapshots);
			fos.write(jsonData.getBytes(StandardCharsets.UTF_8));
			System.out.println("[DataCollector] Saved continuous data file: " + jsonFile.getName());
		} catch (IOException e) {
			System.err.println("[DataCollector] Failed to save JSON data locally: " + e.getMessage());
			e.printStackTrace();
		}
	}

	private void takeAndSaveScreenshot(long timestamp) {
		ScreenshotRecorder.takeScreenshot(client.getFramebuffer(), (originalImage) -> {
			Path tempPngPath = null;
			NativeImage scaledImage = null;
			try {
				int targetWidth = 512;
				int targetHeight = 288;
				scaledImage = new NativeImage(targetWidth, targetHeight, false);
				originalImage.resizeSubRectTo(0, 0, originalImage.getWidth(), originalImage.getHeight(), scaledImage);
				tempPngPath = Paths.get("temp_screenshot_" + UUID.randomUUID() + ".png");
				scaledImage.writeTo(tempPngPath);
				byte[] imageBytes = Files.readAllBytes(tempPngPath);
				saveImageLocally(imageBytes, timestamp);
			} catch (Exception e) {
				System.err.println("[DataCollector] Failed to process and save screenshot: " + e.getMessage());
				e.printStackTrace();
			} finally {
				if (originalImage != null) {
					originalImage.close();
				}
				if (scaledImage != null) {
					scaledImage.close();
				}
				if (tempPngPath != null && Files.exists(tempPngPath)) {
					try {
						Files.delete(tempPngPath);
					} catch (IOException e) {
						System.err.println("[DataCollector] Failed to delete temporary file: " + e.getMessage());
					}
				}
			}
		});
	}

	private static void saveImageLocally(byte[] imageBytes, long timestamp) {
		if (currentSessionId == null) {
			System.err.println("[DataCollector] Session ID is null, cannot save image data.");
			return;
		}

		File sessionDir = new File(SESSION_DATA_DIR, currentSessionId);
		if (!sessionDir.exists()) {
			if (sessionDir.mkdirs()) {
				System.out.println("[DataCollector] Created session directory: " + sessionDir.getAbsolutePath());
			} else {
				System.err.println("[DataCollector] Failed to create session directory: " + sessionDir.getAbsolutePath());
				return;
			}
		}

		File imageFile = new File(sessionDir, "screenshot_" + timestamp + ".png");
		try (FileOutputStream fos = new FileOutputStream(imageFile)) {
			fos.write(imageBytes);
			System.out.println("[DataCollector] Saved screenshot file: " + imageFile.getName());
		} catch (IOException e) {
			System.err.println("[DataCollector] Failed to save image data locally: " + e.getMessage());
			e.printStackTrace();
		}
	}

	private void uploadSavedData() {
		if (client.player == null || client.world == null) {
			System.out.println("[DataUploader] Player or world not available, skipping upload.");
			return;
		}

		System.out.println("[DataUploader] Starting to upload saved data...");
		if (currentSessionId == null) {
			System.out.println("[DataUploader] Session ID is null, skipping upload.");
			return;
		}

		File sessionDir = new File(SESSION_DATA_DIR, currentSessionId);
		if (!sessionDir.exists()) {
			System.out.println("[DataUploader] Session directory does not exist, skipping upload.");
			return;
		}

		File[] filesToUploadArray = sessionDir.listFiles();
		List<File> filesToUpload = new ArrayList<>();
		if (filesToUploadArray != null) {
			Arrays.sort(filesToUploadArray, Comparator.comparing(File::getName));
			for (File file : filesToUploadArray) {
				if (file.isFile()) {
					filesToUpload.add(file);
				}
			}
		}

		if (filesToUpload.isEmpty()) {
			System.out.println("[DataUploader] No data to upload for this session.");
			return;
		}

		System.out.println("[DataUploader] Found " + filesToUpload.size() + " files to upload. Attempting to connect to server...");

		// Try to connect to the public server first
		String hostToUse = PUBLIC_SERVER_HOST;
		try (Socket socket = new Socket()) {
			socket.connect(new InetSocketAddress(hostToUse, SERVER_PORT), 5000);
			System.out.println("[DataUploader] Connected to public server at " + hostToUse);

			// If connection is successful, send the data
			DataOutputStream dataOutputStream = new DataOutputStream(socket.getOutputStream());

			// Send player UUID and name using a 4-byte length prefix
			byte[] uuidBytes = client.player.getUuidAsString().getBytes(StandardCharsets.UTF_8);
			dataOutputStream.writeInt(uuidBytes.length);
			dataOutputStream.write(uuidBytes);

			byte[] nameBytes = client.player.getName().getString().getBytes(StandardCharsets.UTF_8);
			dataOutputStream.writeInt(nameBytes.length);
			dataOutputStream.write(nameBytes);

			System.out.println("[DataUploader] Sent player UUID and name to server.");

			dataOutputStream.writeInt(filesToUpload.size());
			System.out.println("[DataUploader] Sent file count: " + filesToUpload.size());

			List<File> successfullyUploadedFiles = new ArrayList<>();
			for (File file : filesToUpload) {
				try {
					Path filePath = file.toPath();
					byte[] fileBytes = Files.readAllBytes(filePath);

					byte[] filenameBytes = file.getName().getBytes(StandardCharsets.UTF_8);
					dataOutputStream.writeInt(filenameBytes.length);
					dataOutputStream.write(filenameBytes);

					dataOutputStream.writeInt(fileBytes.length);
					dataOutputStream.write(fileBytes);

					successfullyUploadedFiles.add(file);
					System.out.println("[DataUploader] Successfully sent file: " + file.getName());
				} catch (IOException e) {
					System.err.println("[DataUploader] Failed to read or write file " + file.getName() + ": " + e.getMessage());
				}
			}
			dataOutputStream.flush();
			System.out.println("[DataUploader] All session data uploaded successfully!");

			for (File file : successfullyUploadedFiles) {
				Files.delete(file.toPath());
			}

			File[] remainingFiles = sessionDir.listFiles();
			if (remainingFiles == null || remainingFiles.length == 0) {
				Files.delete(sessionDir.toPath());
				System.out.println("[DataUploader] Deleted empty session directory.");
			}
			System.out.println("[DataUploader] Data successfully uploaded and files deleted!");
		} catch (IOException e) {
			System.err.println("[DataUploader] Failed to connect to public server at " + hostToUse + ": " + e.getMessage());

			// Fallback to local server
			System.out.println("[DataUploader] Falling back to local server at " + LOCAL_SERVER_HOST);
			hostToUse = LOCAL_SERVER_HOST;

			try (Socket socket = new Socket()) {
				socket.connect(new InetSocketAddress(hostToUse, SERVER_PORT), 5000);
				System.out.println("[DataUploader] Connected to local server at " + hostToUse);

				// If connection is successful, send the data
				DataOutputStream dataOutputStream = new DataOutputStream(socket.getOutputStream());

				// Send player UUID and name using a 4-byte length prefix
				byte[] uuidBytes = client.player.getUuidAsString().getBytes(StandardCharsets.UTF_8);
				dataOutputStream.writeInt(uuidBytes.length);
				dataOutputStream.write(uuidBytes);

				byte[] nameBytes = client.player.getName().getString().getBytes(StandardCharsets.UTF_8);
				dataOutputStream.writeInt(nameBytes.length);
				dataOutputStream.write(nameBytes);

				System.out.println("[DataUploader] Sent player UUID and name to server.");

				dataOutputStream.writeInt(filesToUpload.size());
				System.out.println("[DataUploader] Sent file count: " + filesToUpload.size());

				List<File> successfullyUploadedFiles = new ArrayList<>();
				for (File file : filesToUpload) {
					try {
						Path filePath = file.toPath();
						byte[] fileBytes = Files.readAllBytes(filePath);

						byte[] filenameBytes = file.getName().getBytes(StandardCharsets.UTF_8);
						dataOutputStream.writeInt(filenameBytes.length);
						dataOutputStream.write(filenameBytes);

						dataOutputStream.writeInt(fileBytes.length);
						dataOutputStream.write(fileBytes);

						successfullyUploadedFiles.add(file);
						System.out.println("[DataUploader] Successfully sent file: " + file.getName());
					} catch (IOException e2) {
						System.err.println("[DataUploader] Failed to read or write file " + file.getName() + ": " + e2.getMessage());
					}
				}
				dataOutputStream.flush();
				System.out.println("[DataUploader] All session data uploaded successfully!");

				for (File file : successfullyUploadedFiles) {
					Files.delete(file.toPath());
				}

				File[] remainingFiles = sessionDir.listFiles();
				if (remainingFiles == null || remainingFiles.length == 0) {
					Files.delete(sessionDir.toPath());
					System.out.println("[DataUploader] Deleted empty session directory.");
				}
				System.out.println("[DataUploader] Data successfully uploaded and files deleted!");
			} catch (IOException e3) {
				System.err.println("[DataUploader] Failed to upload data to local server as well: " + e3.getMessage());
				e3.printStackTrace();
			}
		}
	}
}