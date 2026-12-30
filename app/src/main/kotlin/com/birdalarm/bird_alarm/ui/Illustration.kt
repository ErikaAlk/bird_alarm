package com.birdalarm.bird_alarm.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import com.birdalarm.bird_alarm.R

/** 应用的吉祥物，与桌面图标是同一只鸟。用在关于页，每日一鸟没有照片时也用它占位。底色铺满，形状由使用处裁切。 */
@Composable
fun BirdMascot(modifier: Modifier = Modifier) = Image(
    painterResource(R.drawable.bird),
    contentDescription = null,
    modifier.background(colorResource(R.color.launcher_background)).scale(0.78f),
)
