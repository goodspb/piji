/**
 * In-process extensions: code that adds tools and commands to a coding session and reacts to its events, a
 * minimal port of Pi's extension API. An extension implements {@link com.goodspb.piji.coding.extension.PijiExtension}
 * and is passed to {@link com.goodspb.piji.coding.SessionOptions.Builder#extensions}.
 */
@NullMarked
package com.goodspb.piji.coding.extension;

import org.jspecify.annotations.NullMarked;
