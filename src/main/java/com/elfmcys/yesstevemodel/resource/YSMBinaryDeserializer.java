package com.elfmcys.yesstevemodel.resource;

import com.elfmcys.yesstevemodel.YesSteveModel;
import com.elfmcys.yesstevemodel.resource.pojo.RawYsmModel;
import io.netty.buffer.Unpooled;
import rip.ysm.security.YSMByteBuf;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class YSMBinaryDeserializer implements AutoCloseable{

    private final YSMByteBuf reader;
    private final int format;
    private final RawYsmModel model;

    public YSMBinaryDeserializer(byte[] decompressedData) {
        this.reader = new YSMByteBuf(Unpooled.wrappedBuffer(decompressedData));
        this.format = (int) this.reader.readDword();
        this.model = new RawYsmModel();
        this.model.formatVersion = this.format;
    }

    public YSMBinaryDeserializer(byte[] decompressedData, int format) {
        this.reader = new YSMByteBuf(Unpooled.wrappedBuffer(decompressedData));
        this.format = format;
        this.model = new RawYsmModel();
        this.model.formatVersion = this.format;
    }


    /**
     * Old compiled .ysm files built from legacy folders keep arrow.png (the
     * arrow projectile texture) in the player's texture list. The folder
     * deserializer already skips it; do the same here so it is neither
     * selectable nor stored as a player's texture. Cached format-32 copies go
     * through this path too, so existing caches are fixed without rebuilding.
     */
    private void dropArrowHelperTexture() {
        Map<String, RawYsmModel.RawTexture> textures = model.mainEntity.textures;
        if (textures.size() < 2) return;
        textures.keySet().removeIf(name -> textures.size() > 1
                && ("arrow.png".equalsIgnoreCase(name) || "arrow".equalsIgnoreCase(name)));
    }

    private RawYsmModel deserializeInternal(boolean closeOnExit) {
        YesSteveModel.LOGGER.debug("[BPM] Deserializing format {} file", format);
        if (format < 4) {
            deserializeLegacyV1();
        } else if (format <= 15) {
            deserializeLegacyV15();
        } else {
            deserializeModern();
        }

        dropArrowHelperTexture();

        model.projectiles.entrySet().removeIf(entry -> { // Legacy formats may have animations without models or textures
            RawYsmModel.RawSubEntity sub = entry.getValue();
            return sub.model == null || sub.textures.isEmpty();
        });

        int offset = reader.getOffset(); // Get the offset before closing
        if (closeOnExit) {
            this.reader.close();
        }
        YesSteveModel.LOGGER.debug("[BPM] End offset: 0x{}", Integer.toHexString(offset));
        return model;
    }

    public RawYsmModel deserialize() {
        return deserializeInternal(true);
    }

    public RawYsmModel deserializeKeepOpen() {
        return deserializeInternal(false);
    }

    public void parseYSMFooter(RawYsmModel footer) {
        if (format < 9 || !reader.getRawBuf().isReadable()) {
            return;
        }
        int footerOffset = reader.getOffset();
        try {
            if (format > 26) { // >26 stores a footer version number
                model.footer.version = reader.readVarInt();
            } else {
                model.footer.version = format;
            }
            if (!reader.getRawBuf().isReadable()) return;
            model.footer.unkInt1 = reader.readVarInt();
            if (!reader.getRawBuf().isReadable()) return;
            model.footer.rand = reader.readString();
            if (!reader.getRawBuf().isReadable()) return;
            model.footer.time = reader.readVarLong();
            if (!reader.getRawBuf().isReadable()) return;
            model.footer.extra = reader.readString();
            if (format >= 24 && reader.getRawBuf().isReadable()) {
                model.footer.unkInt2 = reader.readVarInt();
            }
        } catch (IndexOutOfBoundsException | IllegalArgumentException error) {
            // Cached format-32 files from older BPM releases can end right
            // after the model payload or use a footer layout we do not know.
            // Footer fields are metadata only; rejecting the entire geometry
            // here makes a valid model silently fall back to the default one.
            reader.setOffset(footerOffset);
            model.footer.version = 0;
            model.footer.unkInt1 = 0;
            model.footer.rand = "";
            model.footer.time = 0L;
            model.footer.extra = "";
            model.footer.unkInt2 = 0;
        }
    }

    private void deserializeLegacyV1() {
        int unknownNeedSkipBytes = reader.readVarInt();
        reader.skipBytes(unknownNeedSkipBytes);

        List<RawYsmModel.RawGeometry> tempModels = new ArrayList<>();
        int modelCount = reader.readVarInt();
        for (int i = 0; i < modelCount; ++i) {
            int modelId = reader.readVarInt(); // Deprecated or used only as an internal ID
            int unknownMustBeOneFlag = reader.readVarInt();
            if (unknownMustBeOneFlag != 1) throw new RuntimeException("Expected 1");
            RawYsmModel.RawGeometry rawGeometry = parseModels();
            rawGeometry.modelType = modelId;
            tempModels.add(rawGeometry);
        }
        assignMainModels(tempModels, true);

        Map<Integer, RawYsmModel.RawAnimationFile> tempAnims = new HashMap<>();
        int animationBlobCount = reader.readVarInt();
        for (int i = 0; i < animationBlobCount; ++i) {
            int animationId = reader.readVarInt();
            int unknownPadding = reader.readVarInt();
            if (unknownPadding != 1) throw new RuntimeException("Expected 1");
            RawYsmModel.RawAnimationFile rawAnimationFile = parseAnimations();

            String animKey = YSMFolderDeserializer.getAnimKeyFromType(animationId);
            if (animationId == 5) {
                RawYsmModel.RawSubEntity arrowEntity = model.projectiles.computeIfAbsent("minecraft:arrow", k -> {
                    RawYsmModel.RawSubEntity newSub = new RawYsmModel.RawSubEntity();
                    newSub.identifier = k;
                    return newSub;
                });
                arrowEntity.animationFiles.put(animKey, rawAnimationFile);
            } else {
                model.mainEntity.animationFiles.put(animKey, rawAnimationFile);
            }

            rawAnimationFile.animType = animationId;
            tempAnims.put(animationId, rawAnimationFile);
        }

        List<RawYsmModel.RawTexture> tempTextures = new ArrayList<>();
        int customTextureCount = reader.readVarInt();
        for (int i = 0; i < customTextureCount; ++i) {
            RawYsmModel.RawTexture tex = new RawYsmModel.RawTexture();
            tex.name = reader.readString();
            if (format < 4) {
                int unknownFormatFlag = reader.readVarInt();
                if (unknownFormatFlag != 0x01) throw new RuntimeException("Expected 0x01");
            }
            tex.data = reader.readByteArray();
            tex.width = reader.readVarInt();
            tex.height = reader.readVarInt();
            tex.imageFormat = -1; // RGBA


            // C++ эталон: в V1 текстура стрелки называется "/ARROW\\"
            if ("/ARROW\\".equals(tex.name)) {
                RawYsmModel.RawSubEntity arrowEntity = model.projectiles.computeIfAbsent("minecraft:arrow", k -> {
                    RawYsmModel.RawSubEntity newSub = new RawYsmModel.RawSubEntity();
                    newSub.identifier = k;
                    return newSub;
                });
                arrowEntity.textures.put(tex.name, tex);
            } else {
                model.mainEntity.textures.put(tex.name, tex);
            }

            tempTextures.add(tex);
        }

        // Tables backfill Hash
        int modelTableSize = reader.readVarInt();
        for (int i = 0; i < modelTableSize; ++i) {
            int modelId = reader.readVarInt();
            String modelHash = reader.readString();
            for (RawYsmModel.RawGeometry tempModel : tempModels) {
                if (tempModel.modelType == modelId)
                    tempModel.sha256 = modelHash;
            }
        }

        int animationTableSize = reader.readVarInt();
        for (int i = 0; i < animationTableSize; ++i) {
            int animationId = reader.readVarInt();
            tempAnims.get(animationId).fileHash = reader.readString();
        }

        int textureTableSize = reader.readVarInt();
        for (int i = 0; i < textureTableSize; ++i) {
            String textureName = reader.readString();
            String textureHash = reader.readString();
            RawYsmModel.RawTexture tex = model.mainEntity.textures.get(textureName);
            if (tex != null) tex.hash = textureHash;
        }

        String unkString = reader.readString();
        model.properties.sha256 = unkString;
    }

    private void deserializeLegacyV15() {
        int unknownNeedSkipBytes = reader.readVarInt();
        reader.skipBytes(unknownNeedSkipBytes);

        List<RawYsmModel.RawGeometry> tempModels = new ArrayList<>();
        int modelCount = reader.readVarInt();
        for (int i = 0; i < modelCount; ++i) {
            int modelId = reader.readVarInt();
            int unknownPadding = reader.readVarInt();
            if (unknownPadding != 1) throw new RuntimeException("Expected 1");
            RawYsmModel.RawGeometry rawGeometry = parseModels();
            rawGeometry.modelType = modelId;
            tempModels.add(rawGeometry);
        }

        assignMainModels(tempModels, true); //TODO

        Map<Integer, RawYsmModel.RawAnimationFile> tempAnims = new HashMap<>();
        int animationBlobCount = reader.readVarInt();
        for (int i = 0; i < animationBlobCount; ++i) {
            int animationId = reader.readVarInt();
            int unknownPadding = reader.readVarInt();
            if (unknownPadding != 1) throw new RuntimeException("Expected 1");
            RawYsmModel.RawAnimationFile rawAnimationFile = parseAnimations();

            String animKey = YSMFolderDeserializer.getAnimKeyFromType(animationId);
            if (animationId == 5) {
                RawYsmModel.RawSubEntity arrowEntity = model.projectiles.computeIfAbsent("minecraft:arrow", k -> {
                    RawYsmModel.RawSubEntity newSub = new RawYsmModel.RawSubEntity();
                    newSub.identifier = k;
                    return newSub;
                });
                arrowEntity.animationFiles.put(animKey, rawAnimationFile);
            } else {
                model.mainEntity.animationFiles.put(animKey, rawAnimationFile);
            }

            rawAnimationFile.animType = animationId;
            tempAnims.put(animationId, rawAnimationFile);
        }

        if (format > 9) {
            parseAnimationControllers(model.mainEntity.animationControllerFiles, false);
            int animationControllerTableSize = reader.readVarInt();
            for (int i = 0; i < animationControllerTableSize; ++i) {
                String controllerName = reader.readString();
                String controllerHash = reader.readString();
                for (RawYsmModel.RawAnimationControllerFile file : model.mainEntity.animationControllerFiles) {
                    if (controllerName.equals(file.name)) {
                        file.hash = controllerHash;
                        break;
                    }
                }
            }
        }

        int customTextureCount = reader.readVarInt();
        for (int i = 0; i < customTextureCount; ++i) {
            RawYsmModel.RawTexture tex = new RawYsmModel.RawTexture();
            tex.name = reader.readString();
            tex.data = reader.readByteArray();
            tex.width = reader.readVarInt();
            tex.height = reader.readVarInt();
            tex.imageFormat = -1; // RGBA

            int subTextureSize = reader.readVarInt();
            for (int j = 0; j < subTextureSize; ++j) {
                RawYsmModel.RawTexture.SubTexture sub = new RawYsmModel.RawTexture.SubTexture();
                sub.specularType = reader.readVarInt();
                sub.data = reader.readByteArray();
                sub.width = reader.readVarInt();
                sub.height = reader.readVarInt();
                sub.imageFormat = -1; // RGBA
                tex.subTextures.add(sub);
            }

            // Special handling
            if ("/ARROW\\".equals(tex.name)) {
                RawYsmModel.RawSubEntity arrowEntity = model.projectiles.computeIfAbsent("minecraft:arrow", k -> {
                    RawYsmModel.RawSubEntity newSub = new RawYsmModel.RawSubEntity();
                    newSub.identifier = k;
                    return newSub;
                });
                arrowEntity.textures.put(tex.name, tex);
            } else {
                model.mainEntity.textures.put(tex.name, tex);
            }

        }

        // Format 10 does not carry this sound section. Reading it shifts the
        // stream and makes the next string length look enormous.
        if (format > 10) {
            parseSoundFiles();
            int soundTableCount = reader.readVarInt();
            for (int i = 0; i < soundTableCount; ++i) {
                String soundName = reader.readString();
                String soundHash = reader.readString();
                RawYsmModel.RawDataFile sf = model.soundFiles.get(soundName);
                if (sf != null) sf.hash = soundHash;
            }
        }

        List<RawYsmModel.RawImage> tempAvatars = new ArrayList<>();
        int extraTextureCount = reader.readVarInt();
        for (int i = 0; i < extraTextureCount; ++i) {
            RawYsmModel.RawImage avatar = new RawYsmModel.RawImage();
            avatar.name = reader.readString();
            avatar.data = reader.readByteArray();
            avatar.width = reader.readVarInt();
            avatar.height = reader.readVarInt();
            avatar.format = -1; // Compatible with the legacy default RGBA
            tempAvatars.add(avatar);
        }

        // Tables backfill Hash
        int modelTableSize = reader.readVarInt();
        for (int i = 0; i < modelTableSize; ++i) {
            int modelId = reader.readVarInt();
            String modelHash = reader.readString();
            for (RawYsmModel.RawGeometry tempModel : tempModels) {
                if (tempModel.modelType == modelId)
                    tempModel.sha256 = modelHash;
            }
        }

        int animationTableSize = reader.readVarInt();
        for (int i = 0; i < animationTableSize; ++i) {
            int animationId = reader.readVarInt();
            String animationHash = reader.readString();
//            if (tempAnims.get(animationId) == null) {
//                "".hashCode();
//
//            }
            tempAnims.get(animationId).fileHash = animationHash;
        }

        int textureTableSize = reader.readVarInt();
        for (int i = 0; i < textureTableSize; ++i) {
            String textureName = reader.readString();
            String textureHash = reader.readString();
            RawYsmModel.RawTexture tex = model.mainEntity.textures.get(textureName);
            if (tex != null) {
                tex.hash = textureHash;
            }
            int subTextureSize = reader.readVarInt();
            for (int j = 0; j < subTextureSize; ++j) {
                int specularType = reader.readVarInt();
                String specialImageHash = reader.readString();
                // Fix legacy versions discarding the sub-texture Hash
                if (tex != null) {
                    for (RawYsmModel.RawTexture.SubTexture sub : tex.subTextures) {
                        if (sub.specularType == specularType) {
                            sub.hash = specialImageHash;
                            break;
                        }
                    }
                }
            }
        }
        for (RawYsmModel.RawSubEntity value : model.projectiles.values()) {
            for (RawYsmModel.RawTexture rawTexture : value.textures.values()) {
                model.mainEntity.textures.remove(rawTexture.name);
            }
        }

        if (format == 10) {
            // Some format-10 exports use an older optional metadata tail.
            // The render data above is complete, so retain it if that tail
            // cannot be interpreted by the newer layout.
            int metadataOffset = reader.getOffset();
            try {
                parseYSMJson();
            } catch (IndexOutOfBoundsException | IllegalArgumentException ignored) {
                reader.setOffset(metadataOffset);
            }
        } else {
            parseYSMJson();
        }

        for (int i = 0; i < tempAvatars.size(); i++) {
            RawYsmModel.RawImage avatar = tempAvatars.get(i);
            if (i < model.metadata.authors.size()) {
                model.metadata.authors.get(i).avatar = avatar.name;
                model.metadata.authors.get(i).avatarImage = avatar;
            } else {
                model.metadata.extraAvatars.add(avatar);
            }
        }
    }

    private void deserializeModern() {
        parseSoundFiles();
        parseFunctionFiles();
        parseLanguageFiles();

        if (format < 26) {
            int subEntityTotalCount = reader.readVarInt();
            for (int i = 0; i < subEntityTotalCount; ++i) {
                parseSubEntity(model.vehicles, "SubEntity", i);
            }
            int footerFlag = reader.readVarInt(); // always 00
        } else {
            int vehiclesTotalCount = reader.readVarInt();
            for (int i = 0; i < vehiclesTotalCount; ++i) parseSubEntity(model.vehicles, "Vehicle", i);

            int projectilesTotalCount = reader.readVarInt();
            for (int i = 0; i < projectilesTotalCount; ++i) parseSubEntity(model.projectiles, "Projectile", i);
        }

        int unknownEntityFlag = reader.readVarInt();
        if (unknownEntityFlag != 1) throw new RuntimeException("Expected 1 after SubEntities");

        int animationCount = reader.readVarInt();
        for (int i = 0; i < animationCount; ++i) {
            int type = reader.readVarInt();
            String hash = reader.readString();

            RawYsmModel.RawAnimationFile animRef = parseAnimations();
            model.mainEntity.animationFiles.put(
                    YSMFolderDeserializer.getAnimKeyFromType(type),
                    animRef
            );
            animRef.animType = type;
            animRef.fileHash = hash;
        }

        parseAnimationControllers(model.mainEntity.animationControllerFiles,true);

        parseTextureFiles(model.mainEntity.textures);

        int modelTotalCount = reader.readVarInt();
        List<RawYsmModel.RawGeometry> tempMainModels = new ArrayList<>();
        for (int i = 0; i < modelTotalCount; ++i) {
            int modelType = reader.readVarInt();
            String hash = reader.readString();

            RawYsmModel.RawGeometry geoRef = parseModels();
            geoRef.sha256 = hash;
            geoRef.modelType = modelType;
            tempMainModels.add(geoRef);
            YesSteveModel.LOGGER.debug("[BPM] Model table entry: id={}, hash={}", modelType, hash);
        }
        assignMainModels(tempMainModels, false);

        parseYSMJson();
    }

    private void parseSubEntity(Map<String, RawYsmModel.RawSubEntity> targetMap, String categoryName, int index) {
        RawYsmModel.RawSubEntity subEntity = new RawYsmModel.RawSubEntity();
        String subModuleName = "";
        if (format <= 26) {
            subModuleName = reader.readString();
            subEntity.identifier = subModuleName;
        } else {
            subEntity.identifier = categoryName + "_" + index; // >=26 has no Header Name
        }
        int animationCount = reader.readVarInt();
        for (int i = 0; i < animationCount; ++i) {
            String hash = reader.readString();
            RawYsmModel.RawAnimationFile rawAnimationFile = parseAnimations();
            subEntity.animationFiles.put(
                    categoryName,
                    rawAnimationFile
            );
            rawAnimationFile.fileHash = hash;
        }

        parseAnimationControllers(subEntity.animationControllerFiles, false);

        RawYsmModel.RawTexture baseTex = new RawYsmModel.RawTexture();
        SpecialImageResult imgRes = parseSpecialImage();
        baseTex.hash = imgRes.hash;
        baseTex.data = imgRes.data;
        baseTex.width = reader.readVarInt();
        baseTex.height = reader.readVarInt();
        baseTex.imageFormat = reader.readVarInt();
        baseTex.unknownFlag = reader.readVarInt();
        baseTex.name = "base_texture_" + index;
        subEntity.textures.put(baseTex.name, baseTex);

        // Sub Textures
        int subTextureSize = reader.readVarInt();
        for (int i = 0; i < subTextureSize; ++i) {
            RawYsmModel.RawTexture.SubTexture subTex = new RawYsmModel.RawTexture.SubTexture();
            subTex.specularType = reader.readVarInt();
            SpecialImageResult specRes = parseSpecialImage();
            subTex.hash = specRes.hash;
            subTex.data = specRes.data;
            subTex.width = reader.readVarInt();
            subTex.height = reader.readVarInt();
            subTex.imageFormat = reader.readVarInt();
            subTex.unknownFlag = reader.readVarInt();
            baseTex.subTextures.add(subTex);
        }

        String modelHash = reader.readString();
        subEntity.model = parseModels();
        subEntity.model.sha256 = modelHash;


        if (format > 26) {
            // >=26.3: за моделью может идти список имён сущностей (вместо одного) — все матчятся на одну геометрию
            int footerNameCount = reader.readVarInt();
            String[] footerNames = new String[footerNameCount];
            for (int i = 0; i < footerNameCount; i++) {
                footerNames[i] = reader.readString();
            }
            if (footerNameCount == 0) {
                return; // C++ эталон: без имён модель не регистрируется
            }
            subEntity.matchIds = footerNames;
            subEntity.identifier = footerNames[0];
        }

        // Ключ карты только внутренний: matchIds хранятся отдельно, поэтому при
        // совпадении первого имени даём уникальный ключ, а не затираем соседа.
        String key = subEntity.identifier;
        if (targetMap.containsKey(key)) {
            int suffix = 1;
            while (targetMap.containsKey(key + "#" + suffix)) {
                suffix++;
            }
            if (subEntity.matchIds == null) {
                subEntity.matchIds = new String[]{subEntity.identifier};
            }
            key = key + "#" + suffix;
        }
        targetMap.put(key, subEntity);
    }

    private RawYsmModel.RawGeometry parseModels() {
        RawYsmModel.RawGeometry geo = new RawYsmModel.RawGeometry();

        int boneCount = reader.readVarInt();
        validateCapacity(boneCount, 1, "bones");
        for (int i = 0; i < boneCount; i++) {
            RawYsmModel.RawBone bone = new RawYsmModel.RawBone();
            bone.parentName = reader.readString();
            int cubeCount = reader.readVarInt();
            validateCapacity(cubeCount, 1, "cubes");

            for (int j = 0; j < cubeCount; j++) {
                RawYsmModel.RawCube cube = new RawYsmModel.RawCube();
                int faceCount = reader.readVarInt();
                validateCapacity(faceCount, 1, "faces");
                for (int k = 0; k < faceCount; k++) {
                    RawYsmModel.RawFace face = new RawYsmModel.RawFace();
                    face.normal = readVector3D(); // normal
                    for (int v = 0; v < 4; v++) {
                        face.positions[v] = readVector3D(); // position
                        face.u[v] = reader.readFloat(); // u
                        face.v[v] = reader.readFloat(); // v
                    }
                    cube.faces.add(face);
                }
                cube.unkInt1 = reader.readVarInt();
                cube.unkInt2 = reader.readVarInt();
                cube.unkInt3 = reader.readVarInt();
                bone.cubes.add(cube);
            }

            bone.name = reader.readString();
            bone.unkPad1 = reader.readVarInt();
            bone.unkPad2 = reader.readVarInt();
            bone.unkPad3 = reader.readVarInt();
            bone.unkPad4 = reader.readVarInt();
            bone.unkPad5 = reader.readVarInt();

            bone.pivot = readVector3D();
            bone.rotation = readVector3D();
            geo.bones.add(bone);
        }


        geo.identifier = reader.readString();
        geo.textureHeight = reader.readFloat();
        geo.textureWidth = reader.readFloat();
        geo.visibleBoundsHeight = reader.readFloat();
        geo.visibleBoundsWidth = reader.readFloat();

        int visibleBoundsOffsetSize = reader.readVarInt();
        validateCapacity(visibleBoundsOffsetSize, 4, "visibleBoundsOffsetSize");
        geo.visibleBoundsOffset = new float[visibleBoundsOffsetSize];
        for (int i = 0; i < visibleBoundsOffsetSize; i++) {
            geo.visibleBoundsOffset[i] = reader.readFloat();
        }

        geo.unkFloat1 = reader.readFloat();
        geo.unkFloat2 = reader.readFloat();

        int hasInfoJsonFlag = reader.readVarInt();
        if (hasInfoJsonFlag > 0) {
            parseLegacyYSMInfo();
        }

        geo.footerPad1 = reader.readVarInt();
        geo.footerPad2 = reader.readVarInt();
        geo.footerPad3 = reader.readVarInt();

        return geo;
    }

    private void parseYSMJson() {
        model.properties.sha256 = reader.readString();
        int isNewVersionYsm = reader.readVarInt();

        if (isNewVersionYsm != 0) {
            if (format <= 15) {
                reader.readVarInt(); // unknown
            }

            model.metadata.name = reader.readString();
            model.metadata.tips = reader.readString();
            model.metadata.licenseType = reader.readString();
            model.metadata.licenseDescription = reader.readString();

            int authorsCount = reader.readVarInt();
            for (int i = 0; i < authorsCount; i++) {
                RawYsmModel.RawMetadata.Author author = new RawYsmModel.RawMetadata.Author();
                author.name = reader.readString();
                author.role = reader.readString();
                int contactsCount = reader.readVarInt();
                for (int j = 0; j < contactsCount; j++) {
                    author.contacts.put(reader.readString(), reader.readString());
                }
                author.comment = reader.readString();
                model.metadata.authors.add(author);
            }

            int linksCount = reader.readVarInt();
            for (int i = 0; i < linksCount; i++) {
                model.metadata.links.put(reader.readString(), reader.readString());
            }
        }

        if (isNewVersionYsm == 0 && format <= 15) return;

        model.properties.widthScale = reader.readFloat();
        model.properties.heightScale = reader.readFloat();

        int extraAnimationsCount = reader.readVarInt();
        for (int i = 0; i < extraAnimationsCount; i++) {
            try {
                model.properties.extraAnimations.put(reader.readString(), reader.readString());
            } catch (Throwable ex ){
                throw new RuntimeException("Error reading extra animations at index " + i, ex);
            }
        }

        if (format > 9) { // C++ эталон: buttons/classify с format 10, не 15
            int extraAnimationButtonsCount = reader.readVarInt();
            for (int i = 0; i < extraAnimationButtonsCount; i++) {
                RawYsmModel.ExtraAnimationButton btn = new RawYsmModel.ExtraAnimationButton();
                btn.id = reader.readString();
                btn.name = reader.readString();
                reader.readVarInt(); // buttonPadding

                int configurationFormsCount = reader.readVarInt();
                for (int j = 0; j < configurationFormsCount; j++) {
                    RawYsmModel.ConfigForm form = new RawYsmModel.ConfigForm();
                    form.type = reader.readString();
                    form.title = reader.readString();
                    form.description = reader.readString();
                    form.defaultValue = reader.readString();
                    form.step = reader.readFloat();
                    form.min = reader.readFloat();
                    form.max = reader.readFloat();
                    int labelsSize = reader.readVarInt();
                    for (int l = 0; l < labelsSize; l++) {
                        form.labels.put(reader.readString(), reader.readString());
                    }
                    btn.forms.add(form);
                }
                model.properties.extraAnimationButtons.add(btn);
            }

            int extraAnimationClassifyCount = reader.readVarInt();
            for (int i = 0; i < extraAnimationClassifyCount; i++) {
                RawYsmModel.ExtraAnimationClassify classify = new RawYsmModel.ExtraAnimationClassify();
                classify.id = reader.readString();
                int classificationExtrasCount = reader.readVarInt();
                for (int j = 0; j < classificationExtrasCount; j++) {
                    classify.extras.put(reader.readString(), reader.readString());
                }
                model.properties.extraAnimationClassifies.add(classify);
            }
        }

        model.properties.defaultTexture = reader.readString();
        model.properties.previewAnimation = reader.readString();
        model.properties.isFree = reader.readVarInt() != 0;

        if (format > 4) {
            model.properties.renderLayersFirst = reader.readVarInt() != 0;
        }

        if (format >= 15) {
            model.properties.allCutout = reader.readVarInt() != 0;
            model.properties.disablePreviewRotation = reader.readVarInt() != 0;
        }

        if (format > 15) {
            model.properties.guiNoLighting = reader.readVarInt() != 0;
            if (format >= 32) {
                model.properties.mergeMultilineExpr = reader.readVarInt() != 0;
            }

            model.properties.guiForeground = reader.readString();
            model.properties.guiBackground = reader.readString();

            int avatarsCount = reader.readVarInt();
            for (int i = 0; i < avatarsCount; i++) {
                RawYsmModel.RawImage avatar = new RawYsmModel.RawImage();
                avatar.name = reader.readString();
                avatar.data = reader.readByteArray();
                avatar.width = reader.readVarInt();
                avatar.height = reader.readVarInt();
                avatar.format = reader.readVarInt();
                avatar.unknownFlag = reader.readVarInt();
                if (i < model.metadata.authors.size()) {
                    model.metadata.authors.get(i).avatar = avatar.name;
                    model.metadata.authors.get(i).avatarImage = avatar;
                } else {
                    model.metadata.extraAvatars.add(avatar);
                }
            }
        }

        if (format <= 15) return;

        // Format-32 caches produced by older BPM builds end directly with the
        // footer and do not contain this optional image table.  Leave the
        // reader at the footer in that case so old server caches stay usable.
        int backgroundImagesOffset = reader.getOffset();
        try {
            int backgroundImagesCount = reader.readVarInt();
            if (backgroundImagesCount < 0 || backgroundImagesCount > reader.getRawBuf().readableBytes() / 6) {
                reader.setOffset(backgroundImagesOffset);
                return;
            }

            List<RawYsmModel.RawImage> backgroundImages = new ArrayList<>(backgroundImagesCount);
            for (int i = 0; i < backgroundImagesCount; i++) {
                RawYsmModel.RawImage bg = new RawYsmModel.RawImage();
                bg.name = reader.readString();
                bg.data = reader.readByteArray();
                bg.width = reader.readVarInt();
                bg.height = reader.readVarInt();
                bg.format = reader.readVarInt();
                bg.unknownFlag = reader.readVarInt();
                backgroundImages.add(bg);
            }
            model.properties.backgroundImages.addAll(backgroundImages);
        } catch (IndexOutOfBoundsException | IllegalArgumentException ignored) {
            reader.setOffset(backgroundImagesOffset);
        }
    }

    private void parseLegacyYSMInfo() {
        model.metadata.name = reader.readString();
        model.metadata.tips = reader.readString();
        int extraAnimationsCount = reader.readVarInt();
        for (int i = 0; i < extraAnimationsCount; i++) {
            reader.readString(); // extra animation name
        }
        int authorsCount = reader.readVarInt();
        validateCapacity(authorsCount, 1, "authors");
        for (int i = 0; i < authorsCount; i++) {
            RawYsmModel.RawMetadata.Author author = new RawYsmModel.RawMetadata.Author();
            author.name = reader.readString();
            model.metadata.authors.add(author);
        }
        model.metadata.licenseType = reader.readString();
        model.properties.isFree = reader.readVarInt() != 0;
    }

    private RawYsmModel.RawAnimationFile parseAnimations() {
        RawYsmModel.RawAnimationFile animFile = new RawYsmModel.RawAnimationFile();

        int animationCount = reader.readVarInt();
        for (int animIndex = 0; animIndex < animationCount; ++animIndex) {
            RawYsmModel.RawAnimation anim = new RawYsmModel.RawAnimation();
            anim.name = reader.readString();
            anim.length = reader.readFloat() / 20.0f;
            anim.loopMode = reader.readVarInt();

            if (format > 9) {
                anim.unkInt1 = reader.readVarInt();
                anim.unkInt2 = reader.readVarInt();
                int blendWeightMolangCount = reader.readVarInt();
                for (int i = 0; i < blendWeightMolangCount; i++) {
                    // 1 = float
                    // 2 = string
                    byte datatype = reader.readByte();

                    if (datatype == 0x01) {
                        anim.blendWeight = reader.readFloat();
                    } else if (datatype == 0x02) {
                        anim.blendWeight = reader.readString();
                    }
                }
                anim.unkInt4 = reader.readVarInt();
            }

            int boneCount = reader.readVarInt();
            for (int i = 0; i < boneCount; ++i) {
                RawYsmModel.RawBoneAnimation ba = new RawYsmModel.RawBoneAnimation();
                ba.boneName = reader.readString();
                parseChannel(ba.rotation);
                parseChannel(ba.position);
                parseChannel(ba.scale);
                anim.boneAnimations.add(ba);
            }

            // Timeline
            int timelineEventGroupsCount = reader.readVarInt();
            for (int i = 0; i < timelineEventGroupsCount; ++i) {
                RawYsmModel.RawTimelineEvent event = new RawYsmModel.RawTimelineEvent();
                int timelineEventsCount = reader.readVarInt();
                for (int j = 0; j < timelineEventsCount; ++j) {
                    event.events.add(reader.readString());
                }
                event.timestamp = reader.readFloat() / 20.0f;
                anim.timelineEvents.add(event);
            }

            // Effects
            if (format > 10) {
                int soundEffectsCount = reader.readVarInt();
                for (int i = 0; i < soundEffectsCount; i++) {
                    RawYsmModel.RawSoundEffect sfx = new RawYsmModel.RawSoundEffect();
                    sfx.effectName = reader.readString();
                    sfx.timestamp = reader.readFloat() / 20.0f;
                    anim.soundEffects.add(sfx);
                }
            }
            animFile.animations.put(anim.name, anim);
        }

        return animFile;
    }

    private void parseChannel(List<RawYsmModel.RawKeyframe> channel) {
        int keyframeCount = reader.readVarInt();
        if (keyframeCount == 0) return;

        for (int i = 0; i < keyframeCount; i++) {
            RawYsmModel.RawKeyframe kf = new RawYsmModel.RawKeyframe();
            kf.timestamp = reader.readFloat() / 20.0f;
            kf.interpolationMode = reader.readVarInt();

            Object[] firstData = new Object[3];
            for (int j = 0; j < 3; j++) {
                byte datatype = reader.readByte();
                if (datatype == 0x01) {
                    firstData[j] = reader.readFloat();
                } else if (datatype == 0x02) {
                    firstData[j] = reader.readString();
                }
            }

            kf.hasPreData = reader.readVarInt() > 0;
            if (kf.hasPreData) {
                for (int j = 0; j < 3; j++) {
                    byte datatype = reader.readByte();
                    if (datatype == 0x01) {
                        kf.postData[j] = reader.readFloat();
                    } else if (datatype == 0x02) {
                        kf.postData[j] = reader.readString();
                    }
                }

                kf.preData = firstData;
                kf.hasPreData = true;
            } else {

                kf.postData = firstData;
                kf.hasPreData = false;
            }
            channel.add(kf);
        }
    }

    private void parseAnimationControllers(List<RawYsmModel.RawAnimationControllerFile> targetList, boolean readName) {
        int controllerCount = reader.readVarInt();
        for (int i = 0; i < controllerCount; i++) {
            RawYsmModel.RawAnimationControllerFile file = new RawYsmModel.RawAnimationControllerFile();

            if (format <= 15) {
                file.legacyUnknownInt = reader.readVarInt();
                file.name = "legacy_controller_" + i;
            } else {
                if (readName) file.name = reader.readString();
                file.hash = reader.readString();
            }

            parseAnimationControllerBody(file.controllers);
            targetList.add(file);
        }
    }

    private void parseAnimationControllerBody(Map<String, RawYsmModel.RawAnimationController> targetMap) {
        int animationCount = reader.readVarInt();
        for (int animIndex = 0; animIndex < animationCount; ++animIndex) {
            RawYsmModel.RawAnimationController entry = new RawYsmModel.RawAnimationController();
            entry.animationName = reader.readString();
            entry.initialState = reader.readString();

            int statesCount = reader.readVarInt();
            for (int s = 0; s < statesCount; s++) {
                RawYsmModel.RawControllerState state = new RawYsmModel.RawControllerState();
                state.name = reader.readString();

                // animations
                int animationsSize = reader.readVarInt();
                for (int j = 0; j < animationsSize; j++) {
                    state.animations.put(reader.readString(), reader.readString());
                }
                // transitions
                int transitionsSize = reader.readVarInt();
                for (int j = 0; j < transitionsSize; j++) {
                    state.transitions.put(reader.readString(), reader.readString());
                }
                // on_entry
                int onEntryCount = reader.readVarInt();
                for (int j = 0; j < onEntryCount; j++) {
                    state.onEntry.add(reader.readString());
                }
                // on_exit
                int onExitCount = reader.readVarInt();
                for (int j = 0; j < onExitCount; j++) {
                    state.onExit.add(reader.readString());
                }
                // blend_transition
                if (reader.readVarInt() != 0) {
                    state.blendTransitionValue = reader.readFloat();
                } else {
                    int blendTransitionsCount = reader.readVarInt();
                    for (int j = 0; j < blendTransitionsCount; j++) {
                        state.blendTransitions.put(reader.readFloat(), reader.readFloat());
                    }
                }
                state.blendViaShortestPath = reader.readVarInt() != 0;
                // sound_effects (format > 26)
                if (format > 26) {
                    int soundEffectsCount = reader.readVarInt();
                    for (int j = 0; j < soundEffectsCount; j++) {
                        state.soundEffects.add(reader.readString());
                    }
                }
                entry.states.add(state);
            }
            targetMap.put(entry.animationName, entry);
        }
    }

    private void parseSoundFiles() {
        int soundCount = reader.readVarInt();
        for (int i = 0; i < soundCount; i++) {
            String soundName = reader.readString();
            String hash = "";
            if (format > 15) {
                hash = reader.readString(); // soundHash
            }
            byte[] data = reader.readByteArray();
            model.soundFiles.put(soundName, new RawYsmModel.RawDataFile(hash, data));
        }
    }

    private void parseFunctionFiles() {
        int functionCount = reader.readVarInt();
        for (int i = 0; i < functionCount; i++) {
            String functionName = reader.readString();
            String hash = reader.readString();
            byte[] data = reader.readByteArray();
            model.functionFiles.put(functionName, new RawYsmModel.RawDataFile(hash, data));
        }
    }

    private void parseLanguageFiles() {
        int languageCount = reader.readVarInt();
        for (int i = 0; i < languageCount; i++) {
            String languageName = reader.readString();
            String hash = reader.readString();
            int nodesCount = reader.readVarInt();
            Map<String, String> langMap = new java.util.LinkedHashMap<>();
            for (int j = 0; j < nodesCount; j++) {
                langMap.put(reader.readString(), reader.readString());
            }
            model.languageFiles.put(languageName, new RawYsmModel.RawLanguageFile(hash, langMap));
        }
    }

    private void parseTextureFiles(Map<String, RawYsmModel.RawTexture> targetMap) {
        int textureCount = reader.readVarInt();
        for (int i = 0; i < textureCount; i++) {
            RawYsmModel.RawTexture tex = new RawYsmModel.RawTexture();
            tex.name = reader.readString();
            tex.hash = reader.readString();
            tex.data = reader.readByteArray();
            tex.width = reader.readVarInt();
            tex.height = reader.readVarInt();
            tex.imageFormat = reader.readVarInt();
            tex.unknownFlag = reader.readVarInt();

            int subTextureSize = reader.readVarInt();
            for (int j = 0; j < subTextureSize; j++) {
                RawYsmModel.RawTexture.SubTexture subTex = new RawYsmModel.RawTexture.SubTexture();
                subTex.specularType = reader.readVarInt();
                SpecialImageResult specRes = parseSpecialImage();
                subTex.hash = specRes.hash;
                subTex.data = specRes.data;
                subTex.width = reader.readVarInt();
                subTex.height = reader.readVarInt();
                subTex.imageFormat = reader.readVarInt();
                subTex.unknownFlag = reader.readVarInt();
                tex.subTextures.add(subTex);
            }
            targetMap.put(tex.name, tex);
        }
    }

    private SpecialImageResult parseSpecialImage() {
        String imageHash = reader.readString();
        byte[] imageData = reader.readByteArray();
        return new SpecialImageResult(imageHash, imageData);
    }

    private float[] readVector3D() {
        return new float[]{reader.readFloat(), reader.readFloat(), reader.readFloat()};
    }

    private void assignMainModels(List<RawYsmModel.RawGeometry> tempMainModels, boolean legacy) {
        for (RawYsmModel.RawGeometry tempMainModel : tempMainModels) {
            switch (tempMainModel.modelType) {
                case 1:
                    model.mainEntity.mainModel = tempMainModel;
                    break;
                case 2:
                    model.mainEntity.armModel = tempMainModel;
                    break;
                case 3:
                    // C++ эталон: в modern (format > 15) тип 3 в таблице моделей невалиден, стрелка идёт через projectiles
                    if (!legacy) throw new RuntimeException("Unexpected arrow model in modern model table");
                    RawYsmModel.RawSubEntity subEntity = new RawYsmModel.RawSubEntity();
                    subEntity.model = tempMainModel;
                    subEntity.identifier = "minecraft:arrow";
                    model.projectiles.put(subEntity.identifier, subEntity);
                    break;
                default:
                    throw new RuntimeException("Unknown model type: " + tempMainModel.modelType);
            }
        }
    }

    @Override
    public void close() throws Exception {
        if (reader != null) {
            reader.close();
        }
    }

    private static class SpecialImageResult {
        public String hash;
        public byte[] data;
        public SpecialImageResult(String hash, byte[] data) {
            this.hash = hash;
            this.data = data;
        }
    }

    public YSMByteBuf getReader() {
        return reader;
    }

    private void validateCapacity(long elements, long sizePerElement, String type) {
        if (elements < 0 || elements * sizePerElement > reader.getRawBuf().readableBytes()) {
            throw new IllegalArgumentException("Invalid " + type + " count: " + elements);
        }
    }
}
