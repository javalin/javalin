/*
 * Javalin - https://javalin.io
 * Copyright 2017 David Åse
 * Licensed under Apache 2.0: https://github.com/tipsy/javalin/blob/master/LICENSE
 */

package io.javalin

import io.javalin.config.RouterConfig
import io.javalin.router.matcher.PathParser
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class TestPathParserStaticRanges {

    private fun staticParts(path: String, url: String, config: RouterConfig = RouterConfig()): List<String>? =
        PathParser(path, config).staticRanges(url)?.map { url.substring(it) }

    @Test
    fun `ranges point at the static segments of the url`() {
        assertThat(PathParser("/cats/{name}/pic.jpg", RouterConfig()).staticRanges("/Cats/Tom/PIC.jpg"))
            .containsExactly(1..4, 10..16)
    }

    @Test
    fun `static segments are matched ignoring case`() {
        assertThat(staticParts("/cats/{name}/pic.jpg", "/CATS/Tom/Pic.JPG")).containsExactly("CATS", "Pic.JPG")
    }

    @Test
    fun `path params and wildcards are not static`() {
        assertThat(staticParts("/cats/{name}", "/Cats/Tom")).containsExactly("Cats")
        assertThat(staticParts("/files/<path>/end", "/Files/a/B/End")).containsExactly("Files", "End")
        assertThat(staticParts("/cats/*/pic.jpg", "/CATS/a/B/pic.JPG")).containsExactly("CATS", "pic.JPG")
    }

    @Test
    fun `static parts inside a segment with path params are static`() {
        assertThat(staticParts("/cats/{id}.json", "/Cats/Tom.JSON")).containsExactly("Cats", ".JSON")
        assertThat(staticParts("/cats/pic-{id}-{size}.jpg", "/cats/PIC-Tom-Large.JPG")).containsExactly("cats", "PIC-", "-", ".JPG")
    }

    @Test
    fun `path that matches every sub path`() {
        assertThat(staticParts("/cats/{name}*", "/CATS/Tom")).containsExactly("CATS")
        assertThat(staticParts("/cats/{name}*", "/CATS/Tom/Kittens")).containsExactly("CATS")
    }

    @Test
    fun `trailing and multiple slashes are not part of the ranges`() {
        assertThat(staticParts("/cats/{name}", "/Cats/Tom/")).containsExactly("Cats")
        val multipleSlashes = RouterConfig().apply { treatMultipleSlashesAsSingleSlash = true }
        assertThat(staticParts("/cats/{name}/pic.jpg", "//Cats//Tom//PIC.jpg", multipleSlashes)).containsExactly("Cats", "PIC.jpg")
    }

    @Test
    fun `null is returned when the url does not match the path`() {
        assertThat(staticParts("/cats/{name}", "/dogs/Rex")).isNull()
        assertThat(staticParts("/cats/{name}*", "/dogs/Rex/Puppies")).isNull()
    }

}
