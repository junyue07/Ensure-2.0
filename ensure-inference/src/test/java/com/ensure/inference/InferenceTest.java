package com.ensure.inference;

import com.ensure.contracts.SensitiveType;
import com.ensure.inference.InferenceResult.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class InferenceTest {
    private static final List<String> BIO = List.of("O", "B-PERSON", "I-PERSON", "B-ORGANIZATION",
            "I-ORGANIZATION", "B-PROJECT", "I-PROJECT");
    private final BioDecoder decoder = new BioDecoder(BIO);
    @TempDir Path root;

    @Test void config() {
        assertEquals(6, new InferenceConfig(root).intraOpThreads());
        assertThrows(IllegalArgumentException.class, () -> new InferenceConfig(root, 0,1,1,1,1));
        assertThrows(IllegalArgumentException.class, () -> new InferenceConfig(root, 1,1,65,1,1));
        assertThrows(IllegalArgumentException.class, () -> new InferenceConfig(root, 1,1,1,129,1));
        assertThrows(IllegalArgumentException.class, () -> new InferenceConfig(root, 1,1,1,1,0));
    }

    @Test void missingOrInvalidManifest() throws IOException {
        assertThrows(IOException.class, () -> new Inference(new InferenceConfig(root)));
        Files.writeString(root.resolve("manifest.json"), "{\"contract\":{},\"contract\":{}}");
        assertThrows(IOException.class, () -> Deployment.manifest(root));
    }

    @Test void missingAndCorruptModel() throws IOException {
        Path path = root.resolve("model.onnx");
        assertThrows(IOException.class, () -> Deployment.verifyFile(path, ""));
        Files.writeString(path,"abc");
        Deployment.verifyFile(path, "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
        assertThrows(IOException.class, () -> Deployment.verifyFile(path, "0".repeat(64)));
    }

    @Test void labelsMustMatchProtocol() throws IOException {
        var json = new ObjectMapper();
        assertEquals(BIO, Deployment.labels(json.valueToTree(BIO), true));
        assertThrows(IOException.class, () -> Deployment.labels(json.valueToTree(BIO.reversed()), true));
        assertThrows(IOException.class, () -> Deployment.labels(json.valueToTree(BIO), false));
    }

    @Test void viterbiBeatsGreedyAndSkipsPadding() {
        var scores = new float[5][7];
        scores[0][1] = 50;
        scores[1][2] = 20;
        scores[1][0] = 4;
        scores[1][5] = 2;
        scores[2][6] = 8;
        scores[3][4] = 3;
        scores[4][1] = 50;
        int[][] offsets = {{0,0},{0,1},{1,2},{2,3},{0,0}};
        assertArrayEquals(new int[]{0,5,6,0,0}, decoder.decode(scores, offsets));
        assertArrayEquals(new int[5], decoder.decode(new float[5][7], offsets));
    }

    @Test void lowerParentWinsTies() {
        var scores = new float[3][7];
        scores[0][1] = 1;
        scores[2][2] = 2;
        assertArrayEquals(new int[]{1,1,2}, decoder.decode(scores, new int[][]{{0,1},{1,2},{2,3}}));
    }

    @Test void unicodeRecoveryAndRepeatedName() {
        String text = "🧭星河𠀀星河";
        assertEquals(6, Tokens.utf16(text,4));
        var entities = decoder.entities(text, new int[]{0,5,6,0,5,6},
                new int[][]{{0,1},{1,2},{2,3},{3,4},{4,5},{5,6}});
        assertEquals(2, entities.size());
        assertEquals("星河", entities.getLast().surface());
        assertEquals("🧭星河𠀀[E1][MASK][/E1]", Context.render(text,4,6));
        assertEquals("🧭[E1][MASK][/E1]𠀀星河", Context.render(text,1,3));
        assertFalse(entities.toString().contains("星河"));
    }

    @Test void refuseMalformedInput() {
        for (String value : new String[]{null, "", "  ", "\ud800", "甲[E1]", "[/E1]"}) {
            assertEquals(Status.INVALID_INPUT, Inference.validate(value));
        }
        assertEquals(Status.TOO_LONG, Inference.validate("a".repeat(16385)));
        assertThrows(IllegalArgumentException.class, () -> Context.render("[E1]",0,1));
        assertThrows(IllegalStateException.class, () -> decoder.entities("甲",new int[]{2},new int[][]{{0,1}}));
    }

    @Test void stableSoftmaxAndNonfiniteFailure() {
        var labels = Arrays.stream(Disclosure.values()).map(Enum::name).toList();
        var e = new Entity(SensitiveType.PROJECT,0,2,"星河",null,null);
        var out = Context.classify(e, labels, new float[]{-10000,10000,10000,0});
        assertEquals(Disclosure.UNDISCLOSED, out.disclosure());
        assertEquals(.5, out.scores().get(Disclosure.PLANNED));
        assertEquals(0., out.scores().get(Disclosure.UNKNOWN));
        assertThrows(IllegalStateException.class, () -> Context.classify(e, labels, new float[]{1,2,3,Float.NaN}));
    }

    @Test void exactlyOneHiddenTarget() {
        Context.verifyMarker(new long[]{101,103,21128,103,21129,102});
        assertThrows(IllegalStateException.class, () -> Context.verifyMarker(new long[]{21128,100,21129}));
        assertThrows(IllegalStateException.class, () -> Context.verifyMarker(new long[]{21128,103,21129,21129}));
        assertThrows(IllegalStateException.class, () -> Context.verifyMarker(new long[]{21128}));
    }

    @Test void paddingLeavesOffsetsUntouched() {
        var a = new Tokens(new long[]{101,102},new long[]{1,1},new long[2],new String[2],new int[2][2]);
        var b = new Tokens(new long[]{101,100,102},new long[]{1,1,1},new long[3],new String[3],new int[3][2]);
        assertArrayEquals(new long[]{101,102,0},Tokens.pad(List.of(a,b),Tokens::ids)[0]);
        assertArrayEquals(new long[]{1,1,0},Tokens.pad(List.of(a,b),Tokens::attention)[0]);
        assertEquals(2, a.offsets().length);
    }
}
