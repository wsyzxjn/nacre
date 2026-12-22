package dev.nacre;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.logging.LogUtils;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.ResourceProvider;

final class SurfaceAtlas {
    private final int width, height;
    private ByteBuffer normal, specular;
    private int loaded;

    SurfaceAtlas(int width, int height) {
        this.width = width;
        this.height = height;
    }

    private void insert(ResourceProvider resources, Identifier path, int left, int top,
                        int columns, int rows, boolean normals) {
        var resource = resources.getResource(path);
        if (resource.isEmpty()) return;
        try (var input = resource.get().open(); var image = NativeImage.read(input)) {
            if (image.getWidth() != columns || image.getHeight() != rows) {
                LogUtils.getLogger().warn("Nacre expects {}x{} for static surface map {}", columns, rows, path);
                return;
            }
            if (normal == null) {
                int bytes = Math.multiplyExact(width * height, Integer.BYTES);
                normal = ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder());
                specular = ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder());
            }
            copy(image.getPixelsABGR(), columns, left, top, normals);
            ++loaded;
        } catch (IOException failure) {
            LogUtils.getLogger().warn("Cannot decode Nacre surface map {}", path, failure);
        }
    }

    private void copy(int[] pixels, int columns, int left, int top, boolean normals) {
        for (int index = 0; index < pixels.length; index++) {
            int offset = ((top + index / columns) * width + left + index % columns) * Integer.BYTES;
            if (normals) {
                int height = (pixels[index] >>> 24) & 0xfc;
                int flags = (normal.get(offset + 3) & 2) | 1;
                normal.putInt(offset, (pixels[index] & 0xffffff) | ((height | flags) << 24));
            } else {
                specular.putInt(offset, pixels[index]);
                normal.put(offset + 3, (byte) (normal.get(offset + 3) | 2));
            }
        }
    }

    void load(long handle, TextureAtlas atlas, ResourceProvider resources) {
        atlas.texturesByName.forEach((id, sprite) -> {
            if (sprite == atlas.missingSprite() || sprite.isAnimated()) return;
            var contents = sprite.contents();
            int left = Math.round(sprite.getU0() * width), top = Math.round(sprite.getV0() * height);
            var base = id.withPrefix("textures/");
            insert(resources, base.withSuffix("_n.png"), left, top, contents.width(), contents.height(), true);
            insert(resources, base.withSuffix("_s.png"), left, top, contents.width(), contents.height(), false);
        });
        upload(handle, width, height, normal, specular, loaded);
    }

    private static native void upload(long handle, int width, int height, ByteBuffer normal, ByteBuffer specular, int maps);
}
