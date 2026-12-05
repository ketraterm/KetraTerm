/*
 * Copyright 2026 Gagik Sargsyan
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.github.ketraterm.render.api

/** Immutable monochrome outline in authored coordinates with a Y-up axis. */
public interface TerminalRenderGlyph {
    public val pointCount: Int
    public val contourCount: Int
    public val width: Int
    public val unitsPerEm: Int
    public val declaredExtent: Boolean
    public val extentX: Int
    public val extentY: Int
    public val extentWidth: Int
    public val extentHeight: Int
    public val size: Size
    public val horizontal: Align
    public val vertical: Align
    public val padTop: Float
    public val padRight: Float
    public val padBottom: Float
    public val padLeft: Float

    public fun x(index: Int): Int

    public fun y(index: Int): Int

    public fun onCurve(index: Int): Boolean

    /** Inclusive end point of the indicated closed contour. */
    public fun contourEnd(index: Int): Int

    public enum class Size { HEIGHT, ADVANCE, CONTAIN, COVER, STRETCH }

    public enum class Align { START, CENTER, END, BASELINE }
}
