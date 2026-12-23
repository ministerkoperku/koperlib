package com.koper.koper_lib.kodel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

class KodelPlayerAnimTest {

    @Test
    void itemBindingReadsEveryKey() {
        var b = KodelPlayerAnim.parse(JsonParser.parseString(
            "{\"model\":\"mod:player_gun\",\"hold\":\"hold\",\"use\":\"aim\",\"follow_look\":[\"rightArm\"],\"first_person\":false}"));
        assertEquals("player_gun", b.model());
        assertEquals("hold", b.hold());
        assertEquals("aim", b.use());
        assertTrue(b.followLook().contains("rightArm"));
        assertFalse(b.firstPerson());
    }

    @Test
    void firstPersonIsOnUnlessSaidOtherwise() {
        var b = KodelPlayerAnim.parse(JsonParser.parseString("{\"model\":\"player_gun\",\"hold\":\"hold\"}"));
        assertTrue(b.firstPerson());
        assertNull(b.use());
    }

    @Test
    void bindingWithoutModelIsRefused() {
        assertNull(KodelPlayerAnim.parse(JsonParser.parseString("{\"hold\":\"hold\"}")));
    }

    @Test
    void sidesSwapForTheOtherHand() {
        assertEquals("leftArm", KodelPlayerAnim.otherSide("rightArm"));
        assertEquals("RightItem", KodelPlayerAnim.otherSide("LeftItem"));
        assertEquals("left_leg", KodelPlayerAnim.otherSide("right_leg"));
        assertEquals("body", KodelPlayerAnim.otherSide("body"));
    }
}
