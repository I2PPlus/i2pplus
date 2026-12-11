/*
 * Copyright 2012 ZXing authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.zxing.client.j2se;

import java.awt.image.BufferedImage;

/**
 * <p>Encapsulates custom configuration used in methods of {@link MatrixToImageWriter}.
 */
public final class MatrixToImageConfig {

  /** <p>Default black on color. */
  public static final int BLACK = 0xFF000000;
  /** <p>Default white off color. */
  public static final int WHITE = 0xFFFFFFFF;

  /** <p>ARGB of a set module. */
  private final int onColor;
  /** <p>ARGB of an unset module. */
  private final int offColor;

  /**
   * <p>
   * Creates a default config with on color {@link #BLACK} and off color {@link #WHITE}, generating normal
   * black-on-white barcodes.
   */
  public MatrixToImageConfig() {
    this(BLACK, WHITE);
  }

  /**
   * <p>Creates a config with the given colors.
   *
   * @param onColor pixel on color, specified as an ARGB value as an int
   * @param offColor pixel off color, specified as an ARGB value as an int
   */
  public MatrixToImageConfig(int onColor, int offColor) {
    this.onColor = onColor;
    this.offColor = offColor;
  }

  /**
   * <p>Get the color that a dark module is drawn in.
   *
   * @return the on color, as an ARGB value
   */
  public int getPixelOnColor() {
    return onColor;
  }

  /**
   * <p>Get the color that a light module is drawn in.
   *
   * @return the off color, as an ARGB value
   */
  public int getPixelOffColor() {
    return offColor;
  }

  /**
   * <p>Get the buffered image color model.
   *
   * @return the color model type
   */
  int getBufferedImageColorModel() {
    if (onColor == BLACK && offColor == WHITE) {
      // Use faster BINARY if colors match default
      return BufferedImage.TYPE_BYTE_BINARY;
    }
    if (hasTransparency(onColor) || hasTransparency(offColor)) {
      // Use ARGB representation if colors specify non-opaque alpha
      return BufferedImage.TYPE_INT_ARGB;
    }
    // Default otherwise to RGB representation with ignored alpha channel
    return BufferedImage.TYPE_INT_RGB;
  }

  /**
   * <p>True when a colour is not fully opaque.
   *
   * @param argb the colour to test
   * @return true if its alpha channel is set
   */
  private static boolean hasTransparency(int argb) {
    return (argb & 0xFF000000) != 0xFF000000;
  }

}
