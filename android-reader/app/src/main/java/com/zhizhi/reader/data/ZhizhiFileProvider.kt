package com.zhizhi.reader.data

import androidx.core.content.FileProvider
import com.zhizhi.reader.R

/**
 * Thin app-owned FileProvider subclass (recommended by AndroidX docs to avoid
 * manifest/classloader collisions on some OEM ROMs) restricted strictly to R.xml.file_paths.
 */
class ZhizhiFileProvider : FileProvider(R.xml.file_paths)
