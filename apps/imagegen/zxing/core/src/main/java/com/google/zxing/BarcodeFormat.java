/*
 * Copyright 2007 ZXing authors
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

package com.google.zxing;

/**
 * <p>Enumerates barcode formats known to this package. Please keep alphabetized.
 *
 */
public enum BarcodeFormat {

  /** <p>Aztec 2D barcode format. */
  AZTEC,

  /** <p>CODABAR 1D format. */
  CODABAR,

  /** <p>Code 39 1D format. */
  CODE_39,

  /** <p>Code 93 1D format. */
  CODE_93,

  /** <p>Code 128 1D format. */
  CODE_128,

  /** <p>Data Matrix 2D barcode format. */
  DATA_MATRIX,

  /** <p>EAN-8 1D format. */
  EAN_8,

  /** <p>EAN-13 1D format. */
  EAN_13,

  /** <p>ITF (Interleaved Two of Five) 1D format. */
  ITF,

  /** <p>MaxiCode 2D barcode format. */
  MAXICODE,

  /** <p>PDF417 format. */
  PDF_417,

  /** <p>QR Code 2D barcode format. */
  QR_CODE,

  /** <p>RSS 14 */
  RSS_14,

  /** <p>RSS EXPANDED */
  RSS_EXPANDED,

  /** <p>UPC-A 1D format. */
  UPC_A,

  /** <p>UPC-E 1D format. */
  UPC_E,

  /** <p>UPC/EAN extension format. Not a stand-alone format. */
  UPC_EAN_EXTENSION

}
