package com.wultonhan.memory

import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

val Ink = Color(0xFF0A1421)
val Paper = Color(0xFFF7F5EF)
val Muted = Color(0xFFB2C3D2)
val Gold = Color(0xFFFFD49F)
val Lagoon = Color(0xFF77E0D1)
val Lilac = Color(0xFFC4B2FF)
val Coral = Color(0xFFFF998F)
val Line = Color(0x24DFEFFF)
val Glass = Color(0xEE152335)
val Tint = Color(0x13DAECFF)

fun hue(value:String) = when(value) {
    "开心" -> Gold
    "想念" -> Lilac
    "平静" -> Lagoon
    "激动" -> Coral
    "未标记" -> Muted
    else -> Paper
}

@Composable
fun Words(
    text:String, size:Int = 17, tint:Color = Paper, bold:Boolean = false,
    modifier: Modifier = Modifier, lines:Int = 1, tracking:Float = 0f
) {
    BasicText(text, modifier, style = TextStyle(color = tint, fontSize = size.sp,
        lineHeight = (size * 1.36f).sp, letterSpacing = tracking.sp,
        fontWeight = if (bold) FontWeight.SemiBold else FontWeight.Normal),
        maxLines = lines, overflow = TextOverflow.Ellipsis)
}

fun Modifier.surface(radius:Int=28) = this
    .clip(RoundedCornerShape(radius.dp))
    .background(Brush.linearGradient(listOf(Color(0xF2203247),Color(0xF0101E31),Color(0xF0152135))))
    .border(1.dp, Line, RoundedCornerShape(radius.dp))

@Composable
fun Modifier.action(label:String, on:Boolean = true, corner:Int = 24, block:()->Unit):Modifier {
    val events = remember { MutableInteractionSource() }
    val hover by events.collectIsHoveredAsState()
    val pressing by events.collectIsPressedAsState()
    return this.clip(RoundedCornerShape(corner.dp))
        .semantics { contentDescription = label }
        .background(if (on && pressing) Color(0x39FAFFFF) else if (on && hover) Tint else Color.Transparent)
        .hoverable(events, enabled = on)
        .clickable(interactionSource = events, indication = null, enabled = on,
            role = Role.Button, onClick = block)
}

@Composable
fun ButtonChip(
    title:String, icon:String = "", modifier: Modifier = Modifier, description:String = title,
    primary:Boolean = false, active:Boolean = false, color:Color = Gold, enabled:Boolean = true,
    large:Boolean = false, ghost:Boolean = false, onClick:()->Unit
) {
    val shape = RoundedCornerShape(32.dp)
    val fill = when {
        !enabled -> Color(0x0FCCCCCC)
        primary -> color
        active -> color.copy(alpha=.17f)
        ghost -> Color.Transparent
        else -> Tint
    }
    val fg = when {
        !enabled -> Muted.copy(alpha=.43f)
        primary -> Ink
        active -> color
        else -> Paper
    }
    Row(modifier.height(if (large) 60.dp else 50.dp).background(fill,shape)
        .border(1.dp,if (active && enabled && !primary) color.copy(alpha=.5f) else Color.Transparent,shape)
        .action(description,enabled,32,onClick)
        .padding(horizontal=if(title.isEmpty()) 0.dp else 11.dp),
        horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        if(icon.isNotEmpty()) Mark(icon,fg,if(large) 26 else 22)
        if(title.isNotEmpty()){
            if(icon.isNotEmpty()) Spacer(Modifier.width(8.dp))
            Words(title,if(large) 20 else 17,fg,primary || active)
        }
    }
}

@Composable
fun SymbolButton(icon:String, description:String, enabled:Boolean=true, active:Boolean=false,
                 color:Color=Gold, onClick:()->Unit) {
    ButtonChip("", icon, Modifier.width(50.dp), description=description,
        active=active, color=color, enabled=enabled, onClick=onClick)
}

@Composable
fun Mark(name:String, color:Color=Paper, dimension:Int=22) {
    Canvas(Modifier.size(dimension.dp)) {
        withTransform({ scale(size.width/24f,size.height/24f,Offset.Zero) }) {
            val edge=Stroke(1.85f,cap=StrokeCap.Round,join=StrokeJoin.Round)
            fun p(x:Float,y:Float)=Offset(x,y)
            fun line(x:Float,y:Float,a:Float,b:Float)=drawLine(color,p(x,y),p(a,b),1.9f,StrokeCap.Round)
            fun ring(x:Float,y:Float,r:Float)=drawCircle(color,r,p(x,y),style=edge)
            fun dot(x:Float,y:Float,r:Float)=drawCircle(color,r,p(x,y))
            fun stroke(block:Path.()->Unit)=drawPath(Path().apply(block),color,style=edge)
            fun solid(block:Path.()->Unit)=drawPath(Path().apply(block),color)
            when(name) {
                "orbit" -> {
                    drawCircle(Brush.linearGradient(listOf(Gold,Color(0xFFDC8463)),p(3f,4f),p(12f,19f)),7.9f,p(12f,12f))
                    drawPath(Path().apply { moveTo(4.5f,13f);cubicTo(9f,9f,13f,17f,19.6f,11f);cubicTo(18f,22f,7f,22f,4.5f,13f) }, Color(0xFF456D85))
                    drawCircle(Paper,2.1f,p(14.1f,9f))
                    drawPath(Path().apply { moveTo(5f,11.3f);cubicTo(-8f,23f,30f,11f,20f,8.6f) },Gold,style=Stroke(.9f,cap=StrokeCap.Round))
                    dot(4.6f,4.7f,1.3f)
                }
                "load" -> {
                    stroke { moveTo(3f,15f); lineTo(3f,19f); quadraticTo(3f,21f,5f,21f)
                        lineTo(19f,21f); quadraticTo(21f,21f,21f,19f); lineTo(21f,15f) }
                    line(12f,3f,12f,15f); line(7.5f,10.5f,12f,15f); line(12f,15f,16.5f,10.5f)
                }
                "details" -> {
                    line(3f,6f,21f,6f)
                    line(3f,12f,21f,12f)
                    line(3f,18f,21f,18f)
                }
                "shuffle" -> {
                    for (direction in listOf(-1f,1f)) {
                        fun h(y: Float) = 12f + direction*y
                        stroke { moveTo(2f,h(-6f)); cubicTo(10f,h(-6f),12f,h(6f),18f,h(6f)); lineTo(22f,h(6f)) }
                        line(19f,h(3f),22f,h(6f)); line(19f,h(9f),22f,h(6f))
                    }
                }
                "play" -> solid { moveTo(6f,3.2f);lineTo(20.8f,12f);lineTo(6f,20.8f);close() }
                "pause" -> { drawRoundRect(color,p(5f,4f),Size(4.7f,16f),CornerRadius(1.5f))
                    drawRoundRect(color,p(14f,4f),Size(4.7f,16f),CornerRadius(1.5f)) }
                "skipBack","skipForward" -> {
                    fun x(v: Float) = if (name == "skipBack") 24f-v else v
                    solid { moveTo(x(4f),4f); lineTo(x(16f),12f); lineTo(x(4f),20f); close() }
                    drawRoundRect(color,p(if (name=="skipBack") 4f else 17f,4f),Size(3f,16f),CornerRadius(1.2f))
                }
                "prev","next" -> {
                    val a=if(name=="prev") 15f else 9f
                    stroke {moveTo(a,5f);lineTo(23f-a,12f);lineTo(a,19f)}
                }
                "plus" -> {line(4f,12f,20f,12f);line(12f,4f,12f,20f)}
                "close" -> {line(5f,5f,19f,19f);line(5f,19f,19f,5f)}
                "eject" -> { solid{moveTo(12f,4f);lineTo(21f,15f);lineTo(3f,15f);close()};line(4f,19f,20f,19f) }
                "trash" -> {stroke {moveTo(5f,6f);lineTo(7f,21f);lineTo(17f,21f);lineTo(19f,6f)}
                    line(3f,6f,21f,6f);line(9f,3f,15f,3f);line(10f,10f,10f,17f);line(14f,10f,14f,17f)}
                "help" -> {ring(12f,12f,9.5f);dot(12f,17f,1.1f)
                    stroke {moveTo(9f,9.5f);cubicTo(9f,5.5f,15.1f,5.5f,15.1f,9.5f);cubicTo(15.1f,12f,12f,11f,12f,14f)}}
                "grid","全部" -> for(x in listOf(3f,13.5f)) for(y in listOf(3f,13.5f))
                    drawRoundRect(color,p(x,y),Size(7.5f,7.5f),CornerRadius(2.1f),style=edge)
                "开心" -> {ring(12f,12f,5.1f); for(i in 0..7) withTransform({rotate(i*45f,p(12f,12f))}){line(12f,1.6f,12f,3.6f)}}
                "平静" -> for(y in listOf(7f,12f,17f)) stroke {moveTo(2f,y);cubicTo(8f,y-5f,16f,y+5f,22f,y)}
                "想念" -> stroke {moveTo(13.8f,2.8f);cubicTo(-1f,2f,-.1f,23f,14f,21f);quadraticTo(20f,20f,21f,14f);cubicTo(12f,17f,8f,8f,13.8f,2.8f);close()}
                "激动" -> stroke{ moveTo(12f,1.5f);quadraticTo(13f,11f,22.5f,12f);quadraticTo(13f,13f,12f,22.5f);quadraticTo(11f,13f,1.5f,12f);quadraticTo(11f,11f,12f,1.5f) }
                "format" -> {drawRoundRect(color,p(2f,5f),Size(20f,14f),CornerRadius(4f),style=edge)
                    ring(7.5f,12f,2.25f);ring(16.5f,12f,2.25f)}
                "photo" -> {drawRoundRect(color,p(2f,3.5f),Size(20f,17f),CornerRadius(3f),style=edge)
                    dot(8f,9f,2f);stroke{moveTo(3f,18f);lineTo(9f,13f);lineTo(12f,15f);lineTo(17f,10f);lineTo(22f,15f)}}
                "volume","muted" -> {
                    stroke {moveTo(2f,9f);lineTo(6f,9f);lineTo(11f,4f);lineTo(11f,20f);lineTo(6f,15f);lineTo(2f,15f);close()}
                    if(name=="volume") for(r in listOf(5f,9f)) drawArc(color,-44f,88f,false,p(12f-r,12f-r),Size(r*2,r*2),style=edge)
                    else {line(15f,9f,21f,15f);line(15f,15f,21f,9f)}
                }
                "loop" -> { for(i in 0..1) withTransform({rotate(i*180f,p(12f,12f))}){
                    stroke {moveTo(3f,12f);quadraticTo(3f,6f,8f,6f);lineTo(20f,6f);lineTo(16.5f,2.5f)}
                    line(20f,6f,16.5f,9.5f)
                }}
                "balls" -> {ring(12f,12f,8.7f);dot(9f,9f,2f);stroke {moveTo(4f,16f);quadraticTo(12f,18f,20f,10f)}}
                "check" -> stroke {moveTo(3f,12f);lineTo(9f,18f);lineTo(21f,5f)}
                else -> ring(12f,12f,7.3f)
            }
        }
    }
}
