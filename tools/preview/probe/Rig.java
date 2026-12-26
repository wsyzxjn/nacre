package preview;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import dev.renderbench.BenchSuite;
import dev.renderbench.BenchWorldManager;
import dev.renderbench.CameraMotion;
import dev.renderbench.CameraMotion.Pose;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Optional;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.vehicle.minecart.AbstractMinecart;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;

/**
 * Standalone filming rig. Camera coordinates are eye coordinates. RenderPearl readback follows the project's
 * Motion probe.
 */
public final class Rig {
    static final Path DIR = Path.of(System.getProperty("preview.dir"));
    static volatile Track active;

    static final class Track {
        final String id;
        final Pose[] frames;
        final double[][] lamp;
        final int settle;
        final double step;
        final BenchSuite.SceneSpec scene;
        int next, completed;
        final FileChannel output;
        final PrintWriter log;
        final long tick0;
        ItemEntity lantern;
        AbstractMinecart trolley;

        Track(String name) throws IOException {
            id = name;
            var list = Files.readAllLines(DIR.resolve(id + ".path"));
            String[] args = list.removeFirst().split(" ");
            settle = Integer.parseInt(args[0]);
            step = Double.parseDouble(args[1]);
            tick0 = Long.parseLong(args[2]);
            Path suite = DIR.resolve("suite.json");
            scene = !Files.exists(suite) ? null : BenchSuite.parseCustomSuite(suite).scenes()
                    .stream().filter(x -> x.id().equals(name)).findFirst().orElse(null);
            frames = list.stream().map(line -> {
                String[] p = line.split(" ");
                return new Pose(Double.parseDouble(p[0]), Double.parseDouble(p[1]), Double.parseDouble(p[2]),
                        Float.parseFloat(p[3]), Float.parseFloat(p[4]));
            }).toArray(Pose[]::new);
            var lampPath = DIR.resolve(id + ".lamp");
            lamp = !Files.isRegularFile(lampPath) ? null : Files.readAllLines(lampPath).stream()
                    .map(text -> Arrays.stream(text.trim().split(" +")).mapToDouble(Double::parseDouble).toArray())
                    .toArray(double[][]::new);
            if (lamp != null
                    && (lamp.length != frames.length || Arrays.stream(lamp).anyMatch(row -> row.length != 6)))
                throw new IOException("Missing lantern position or hand animation");
            next = -settle;
            output = FileChannel.open(
                    DIR.resolve(id + ".rgba"), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            log = new PrintWriter(Files.newBufferedWriter(DIR.resolve(id + ".csv")));
            log.println("i,x,y,z,yaw,pitch,sun,tick,partial,fog,ns");
            System.out.println("RIG_START " + name + " " + frames.length);
        }
    }

    // Readback must not make elapsed shader time depend on disk throughput.
    public static double filmSeconds() {
        Track t = active;
        if (t == null || t.next >= t.frames.length || t.tick0 == 0)
            return -1;
        return ((t.tick0 % 72000) * 0.05 + t.next * t.step / 60.0);
    }

    public static void sampled(float seconds, float period) {
        Track t = active;
        if (t != null && t.next >= 0 && t.next < t.frames.length)
            System.out.println("IRIS_SHOOT_TIME " + t.id + " " + t.next + " " + seconds + " " + period);
    }

    public static boolean filmingLantern(ItemEntity item) {
        Track t = active;
        return t != null && item == t.lantern;
    }

    public static Pose pose() throws IOException {
        String key = System.clearProperty("preview.go");
        if (key != null)
            active = new Track(key);
        Track t = active;
        if (t == null)
            return null;
        var game = Minecraft.getInstance();
        game.getFramerateLimitTracker().onInputReceived();
        if (!game.gui.hud.isHidden())
            game.gui.hud.toggle();
        var p = t.frames[Math.clamp(t.next, 0, t.frames.length - 1)];
        if (t.lamp != null) {
            var q = t.lamp[Math.clamp(t.next, 0, t.lamp.length - 1)];
            if (t.lantern == null) {
                for (var entity : game.level.entitiesForRendering()) {
                    if (entity instanceof AbstractMinecart cart && cart.distanceToSqr(q[0], q[1], q[2]) < 48 * 48)
                        t.trolley = cart;
                    if (entity instanceof ItemEntity item && item.getItem().is(Items.LANTERN)) {
                        if (t.lantern != null)
                            throw new IOException("Multiple lanterns on set");
                        t.lantern = item;
                    }
                }
            }
            var item = t.lantern;
            if (item == null || item.isRemoved())
                throw new IOException("Missing lantern on set");
            item.absSnapTo(q[0], q[1], q[2], 0, 0);
            item.setDeltaMovement(0, 0, 0);
            item.setOldPosAndRot();
            // The in-game item rests on the minecart's fence post. Both are real
            // entities and remain synchronised even with the simulation paused.
            var cart = t.trolley;
            if (cart == null || cart.isRemoved()) throw new IOException("Missing minecart on set");
            if (t.next == -t.settle) {
                cart.setCustomDisplayBlockState(Optional.of(Blocks.SPRUCE_FENCE.defaultBlockState()));
                cart.setDisplayOffset(9);
            }
            cart.absSnapTo(q[0], q[1] - 0.94, q[2], 0, 0);
            cart.setOldPosAndRot();
            cart.setDeltaMovement(0, 0, 0);
            var player = game.player;
            if (player.isSpectator() || !game.options.getCameraType().isFirstPerson())
                throw new IOException("Expected first-person camera and a visible player");
        }
        if (t.scene == null && t.lamp == null)
            return p;

        // GLIDEs use RenderBench's exact camera evaluator for the measurement
        // interval. The short outgoing handles continue along the same tangent.
        var player = game.player;
        double sec = Math.max(0, t.next) / 60.0;
        var body = t.scene != null && sec < t.scene.durationSeconds()
                ? CameraMotion.evaluate(t.scene, sec, t.scene.durationSeconds())
                : new Pose(p.x(), p.y() - player.getEyeHeight(), p.z(), p.yaw(), p.pitch());
        player.absSnapTo(body.x(), body.y(), body.z(), body.yaw(), body.pitch());
        player.setYHeadRot(body.yaw());
        player.setDeltaMovement(0, 0, 0);
        if (t.lamp != null) player.setOldPosAndRot();
        if (t.next % 3 == 0)
            BenchWorldManager.syncPlayerPoseOnServer(game, game.level.dimension().identifier().toString(), body);
        return new Pose(body.x(), body.y() + player.getEyeHeight(), body.z(), body.yaw(), body.pitch());
    }

    public static void lights(ByteBuffer data) {
        Track t = active;
        if (t == null || t.lamp == null || t.next < 0 || t.next >= t.frames.length) return;
        int count = data.getInt(0);
        int mask = data.getInt(4);
        for (int i = 0; i < count; i++) {
            int at = 16 + i * 32;
            String kind = (mask & (1 << i)) == 0 ? "held" : "world";
            StringBuilder row = new StringBuilder("PREVIEW_SOURCE ").append(t.id)
                    .append(" ").append(t.next).append(" ").append(kind);
            for (int j = 0; j < 7; j++) row.append(' ').append(data.getFloat(at + j * 4));
            System.out.println(row);
        }
    }

    public static void clock(GameRenderer r) {
        Track t = active;
        if (t != null && t.lamp != null && t.next < t.frames.length) {
            var q = t.lamp[Math.max(0, t.next)];
            var frame = r.gameRenderState();
            var hands = frame.levelRenderState.playerRenderState.firstPersonHandsAndItems;
            // Let the native first-person pass draw the items. Readback still
            // occurs before the flat HUD, so neither hotbar nor text is baked in.
            frame.guiRenderState.isHudHidden = q[3] <= 0;
            hands.oldMainHandHeight = hands.mainHandHeight = (float) q[3] - .22f;
            hands.oldOffHandHeight = hands.offHandHeight = (float) q[3] + .11f;
            hands.xBob = hands.viewXRot + (float) q[4];
            hands.yBob = hands.viewYRot + (float) q[5];
            if (t.next >= 0) {
                var player = Minecraft.getInstance().player;
                var item = t.lantern;
                var cart = t.trolley;
                System.out.println("PREVIEW_LIGHT " + t.id + " " + t.next
                        + " " + item.getId() + " " + item.getX() + " " + item.getY() + " " + item.getZ()
                        + " " + cart.getId() + " " + cart.getX() + " " + cart.getY() + " " + cart.getZ()
                        + " " + player.getX() + " " + player.getEyeY() + " " + player.getZ()
                        + " " + frame.levelRenderState.cameraRenderState.isFirstPerson
                        + " " + hands.mainHandItem.getItem() + " " + hands.mainHandHeight
                        + " " + hands.offHandItem.getItem() + " " + hands.offHandHeight
                        + " " + !frame.guiRenderState.isHudHidden);
            }
        }
        if (t == null || t.next < 0 || t.next >= t.frames.length || t.step <= 0)
            return;
        var level = r.gameRenderState().levelRenderState;
        // Normal shader time, sampled at the output rate, independent of disk readback.
        double offset = t.step * t.next / 3.0;
        level.gameTime = t.tick0 + (long) offset;
        level.worldPartialTicks = (float) (offset - (long) offset);
    }

    public static void take(GameRenderer r) throws IOException {
        Track t = active;
        if (t == null || t.next >= t.frames.length)
            return;
        int i = t.next++;
        if (i < 0)
            return;
        var target = r.mainRenderTarget();
        var texture = target.getColorTexture();
        int w = target.width, h = target.height, bytes = w * h * 4;
        if (i == 0) {
            Files.writeString(DIR.resolve(t.id + ".size"), w + "x" + h + " " + texture.getFormat());
            System.out.println("RIG_TARGET " + w + " " + h + " " + texture.getFormat());
        }
        if (texture.getFormat().blockSize() != 4)
            throw new IllegalStateException("Unexpected output format");
        var level = r.gameRenderState().levelRenderState;
        var c = level.cameraRenderState;
        t.log.println(i + "," + c.pos.x + "," + c.pos.y + "," + c.pos.z + "," + c.yRot + "," + c.xRot + ","
                + level.skyRenderState.sunAngle + "," + level.gameTime + "," + level.worldPartialTicks + ","
                + c.fogType + "," + System.nanoTime());
        if (i % 60 == 0)
            t.log.flush();
        var device = RenderSystem.getDevice();
        var readback =
                device.createBuffer(() -> "film", GpuBuffer.USAGE_MAP_READ | GpuBuffer.USAGE_COPY_DST, bytes);
        device.createCommandEncoder().copyTextureToBuffer(texture, readback, 0, 0);
        RenderSystem.queueFencedTask(() -> {
            try (readback; var mapped = readback.map(true, false)) {
                var data = mapped.data().duplicate().limit(bytes);
                long pos = (long) i * bytes;
                while (data.hasRemaining()) pos += t.output.write(data, pos);
                if (++t.completed == t.frames.length) {
                    t.output.close();
                    t.log.close();
                    active = null;
                    Files.writeString(DIR.resolve(t.id + ".done"), String.valueOf(t.completed));
                    System.out.println("RIG_COMPLETE " + t.id + " " + t.completed);
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
    }
}
