package com.wultonhan.memory

import com.pico.spatial.core.ecs.CollisionComponent
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.HoverEffectComponent
import com.pico.spatial.core.ecs.InteractableComponent
import com.pico.spatial.core.ecs.ModelComponent
import com.pico.spatial.core.ecs.OpacityControllerComponent
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.resource.Material
import com.pico.spatial.core.ecs.resource.MeshModel
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.ecs.resource.PhysicsMaterialResource
import com.pico.spatial.core.ecs.resource.ShapeResource
import com.pico.spatial.core.math.Quat
import com.pico.spatial.core.math.Vector2
import com.pico.spatial.core.math.Vector3
import com.wultonhan.memory.GlassRailGeometry as G
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** Sweep in arc-length, height and viewer-facing depth. A local frame is rotated
 * at every vertex around the room cylinder. The rail therefore follows the same
 * arc as the balls rather than cutting a chord through their centres. */
internal class GlassRailMesh {
    private val positions = ArrayList<Vector3>()
    private val normals = ArrayList<Vector3>()
    private val faces = ArrayList<Int>()
    private val uv = ArrayList<Vector2>()
    private val sides = 20
    private val circle = List(sides) { (it * PI * 2 / sides).toFloat() }
    private var first = true
    private var code = 0
    // The handles and pages have their own positioned, rotated collision
    // entities. Baking the room radius into those models would translate them twice.
    private var localScale = 0f

    // UV0 encodes a per-surface finish, so the SDK cannot derive
    // tangents by differentiating UVs. Supply an orthonormal frame explicitly.
    private fun model() = MeshModel(positions, faces, normals = normals, uv0 = uv,
        tangents = normals.map(::railTangent))

    private fun vertex(u: Float, h: Float, z: Float, nx: Float, ny: Float, nz: Float, edge: Float = .5f, centreOffset: Float = 0f) {
        // X carries the tint index and finish; independent of PICO UV y flips.
        // Folding the shader coordinate around .5 keeps the finish aligned on
        // platforms that invert the vertical UV attribute.
        // The fractional part of the time finish carries the vertical offset
        // to its spine in ±100 mm. This clips all sides of a turn together.
        uv.add(Vector2((code + .5f + centreOffset*.005f) / 64f, .5f + .5f*edge))
        if (localScale != 0f) {
            positions.add(Vector3(u*localScale,h*localScale,z*localScale))
            normals.add(Vector3(nx,ny,nz))
            return
        }
        val a = u / G.RANGE
        val c = cos(a)
        val s = sin(a)
        val r = (G.RANGE - z) * .001f
        positions.add(Vector3(s*r, h*.001f, -c*r))
        normals.add(Vector3(c*nx - s*nz, ny, s*nx + c*nz))
    }

    private fun triangle(a: Int, b: Int, c: Int) {
        faces.add(a); faces.add(b); faces.add(c)
    }

    private fun begin(channel: Int, finish: Int = 0) {
        first = true
        // UV code 58 is reserved for the animated reel. White uses 59 so
        // its vertical walls never get clipped as the time window scrolls.
        val hue = when (channel) {
            RailWindows.TIME -> 8
            RailWindows.WHITE -> 9
            else -> channel
        }
        code = hue + finish*10
    }

    private fun join(count: Int = sides) {
        if (first) { first = false; return }
        val offset = positions.size - 2*count
        for (i in 0 until count) {
            val a = offset+i
            val b = offset+(i+1)%count
            triangle(a,b,b+count)
            triangle(a,b+count,a+count)
        }
    }

    // A cross section on an upright curve, with its tangent in the u/h plane.
    private fun bend(u: Float, h: Float, z: Float, dx: Float, dy: Float, radius: Float) {
        for (a in circle) {
            val x = -dy*cos(a)
            val y = dx*cos(a)
            val w = sin(a)
            vertex(u+x*radius, h+y*radius, z+w*radius, x,y,w)
        }
        join()
    }

    private fun straight(u: Float, top: Float, bottom: Float, z: Float, radius: Float) {
        bend(u,top,z,0f,-1f,radius)
        bend(u,bottom,z,0f,-1f,radius)
    }

    // Sweep a solid, open-front channel. Its inside, outside and both rolled
    // edges are one closed profile. The back of the opening follows the
    // cylinder, leaving a clear radial approach to every bead.
    private data class Sample(val side: Float, val depth: Float, val ns: Float, val nz: Float, val edge: Float)

    private fun profile(degrees: Float, slopeX: Float = 0f): List<Sample> {
        // The local cross-section reverses on alternate runs. Only extend
        // the side pointing down; at a vertical tangent both lips are even.
        fun angle(side: Float): Float {
            val down = (-side*slopeX).coerceAtLeast(0f)
            return (degrees + 32f*down*down) * (PI/180).toFloat()
        }
        val positive = angle(1f)
        val negative = angle(-1f)
        val centre = (G.CHANNEL_OUTER + G.CHANNEL_INNER)*.5f
        val rim = (G.CHANNEL_OUTER - G.CHANNEL_INNER)*.5f
        return buildList {
            fun wall(inside: Boolean) {
                val radius = if (inside) G.CHANNEL_INNER else G.CHANNEL_OUTER
                val sign = if (inside) -1f else 1f
                for (k in -6 until 6) {
                    val half = if (sign*k < 0f) negative else positive
                    val a = sign*half*k/6f
                    add(Sample(radius*sin(a),-radius*cos(a),sign*sin(a),-sign*cos(a),
                        kotlin.math.abs(k)*.145f))
                }
            }
            fun lip(right: Boolean) {
                val half = if (right) positive else negative
                val side = if (right) 1f else -1f
                for (k in 0 until 4) {
                    val turn = (k*PI/4).toFloat()
                    val tilt = side*half + (if (right) 0f else PI.toFloat()) + turn
                    add(Sample(side*centre*sin(half) + rim*sin(tilt),
                        -centre*cos(half) - rim*cos(tilt),sin(tilt),-cos(tilt),
                        .87f + .13f*sin(turn)))
                }
            }
            wall(false)
            lip(true)
            wall(true)
            lip(false)
        }
    }

    private val colourProfile by lazy(LazyThreadSafetyMode.NONE) { profile(62f) }
    // Reuse the 21 frames for every turn, including the two straight runs.
    private val reelProfiles by lazy(LazyThreadSafetyMode.NONE) {
        List(21) { profile(73f,cos((it*PI/20).toFloat())) }
    }

    // At the bottom of a colour lane the section rotates forward to form
    // a shallow cup. The time reel rotates in the plane of the S instead.
    private fun section(samples: List<Sample>, u: Float, h: Float, dx: Float, dy: Float,
                        tip: Float = 0f, z: Float = 0f, roll: Float = 0f, lowerOpening: Boolean = false) {
        val sn = sin(tip)
        val cs = cos(tip)
        // A small round-over on the top rim and cup joins their flat end
        // faces to the walls. The S reel has no exposed ends (roll = 0).
        val c = cos(roll)
        val s = sin(roll)
        val inset = 2.2f*(1f-c)
        val advance = 2.2f*s
        val endY = if (tip == 0f && !lowerOpening) 1f else -cs
        for (p in samples) {
            val side = p.side - inset*p.ns
            val back = p.depth - inset*p.nz
            val height = h + dx*side + sn*back + endY*advance
            val depth = z + cs*back + sn*advance
            // The cylindrical mapping stretches only the arc component.
            val x = -dy*p.ns*c*G.RANGE / (G.RANGE-depth)
            val y = c*(dx*p.ns + sn*p.nz) + endY*s
            val w = c*cs*p.nz + sn*s
            val scale = 1f/sqrt(x*x+y*y+w*w)
            vertex(u-dy*side,height,depth,x*scale,y*scale,w*scale,
                p.edge + (.97f-p.edge)*s, if (code == 58) h-height else 0f)
        }
        join(samples.size)
    }

    // Close the exposed ends, duplicating their normals to keep the polished
    // faces flat. Bridge the two curved walls, then triangulate each round lip.
    private fun seal(start: Int, firstEnd: Boolean, ny: Float, nz: Float) {
        val base = positions.size
        for (j in 0 until 32) {
            val p = positions[start+j]
            val a = kotlin.math.atan2(p.x,-p.z)
            positions.add(p)
            normals.add(Vector3(-sin(a)*nz,ny,cos(a)*nz))
            uv.add(Vector2(uv[start+j].x, .985f))
        }
        fun face(a: Int, b: Int, c: Int) {
            val i = base + a%32
            val j = base + b%32
            val k = base + c%32
            if (firstEnd) triangle(i,k,j) else triangle(i,j,k)
        }
        for (i in 0 until 12) {
            face(i,i+1,28-i)
            face(i+1,27-i,28-i)
        }
        for (edge in intArrayOf(12,28)) for (i in 1..3) face(edge,edge+i,edge+i+1)
    }

    private fun shaft(index: Int, swapped: Boolean) {
        val u = G.columnArc(index,swapped)
        begin(index,5)
        val head = positions.size
        for (edge in 2 downTo 0)
            section(colourProfile,u,G.TOP+52f,0f,-1f,roll=edge*.62f)
        section(colourProfile,u,G.BOTTOM,0f,-1f)
        seal(head,true,1f,0f)
    }

    private fun outlet(index: Int, swapped: Boolean, closedBottom: Boolean) {
        val u = G.columnArc(index,swapped)
        begin(index,5)
        if (!closedBottom) {
            section(colourProfile,u,G.BOTTOM,0f,-1f)
            for (edge in 0..2) section(colourProfile,u,G.BOTTOM-G.OUTLET+2.2f,0f,-1f,
                roll=edge*.62f, lowerOpening=true)
            // End only the 6 mm glass wall. Nothing spans the bore.
            seal(positions.size-colourProfile.size,false,-1f,0f)
            return
        }
        for (step in 0..10)
            section(colourProfile,u,G.BOTTOM,0f,-1f,(step*PI/20).toFloat())
        // Carry the floor past the ball centre, then turn it upwards.
        // Stop below the swept volume of a full-size ball exiting radially.
        val toe = (104.5*PI/180).toFloat()
        for (step in 0..1)
            section(colourProfile,u,G.BOTTOM,0f,-1f,((90+step*7.25)*PI/180).toFloat(),18f)
        for (edge in 0..2)
            section(colourProfile,u,G.BOTTOM,0f,-1f,toe,18f,edge*.62f)
        val foot = positions.size - colourProfile.size
        seal(foot,false,-cos(toe),sin(toe))
    }

    // The S terminates on its bottom-right tangent. Sweep the last socket
    // around the bead *towards the viewer*, leaving its entire radial exit
    // clear. The downward lip narrows over the first half pitch so it can't
    // fold back through the straight as this side wall turns forward.
    private fun timeCup(u: Float) {
        val h = G.TIME_BOTTOM
        val samples = reelProfiles[10]
        fun ring(angle: Float, z: Float, roll: Float) {
            val sn = sin(angle)
            val cs = cos(angle)
            val c = cos(roll)
            val s = sin(roll)
            val inset = 2.2f*(1f-c)
            for (p in samples) {
                val back = p.depth - inset*p.nz
                val y = h - p.side + inset*p.ns
                val depth = z + cs*back + 2.2f*s
                val x = -sn*p.nz*c*G.RANGE/(G.RANGE-depth)
                val ny = -p.ns*c
                val nz = cs*p.nz*c + s
                val scale = 1f/sqrt(x*x+ny*ny+nz*nz)
                vertex(u-sn*back,y,depth,x*scale,ny*scale,nz*scale,
                    p.edge+(.97f-p.edge)*s,h-y)
            }
            join(samples.size)
        }
        for (edge in 2 downTo 0) ring((PI*.5).toFloat(),16f,edge*.62f)
        for (step in 10 downTo 0) ring((step*PI/20).toFloat(),0f,0f)
    }

    private fun serpentine(swapped: Boolean, turns: IntRange, closedBottom: Boolean) {
        begin(RailWindows.TIME,5)
        val end = RailWindows.ACROSS-1
        val head = positions.size
        if (closedBottom) timeCup(G.timeArc(end,swapped))
        for (row in turns) {
            val right = row%2 != 0
            val direction = if (right) 1f else -1f
            val x0 = G.timeArc(if (right) 0 else end,swapped)
            val x1 = G.timeArc(if (right) end else 0,swapped)
            val y = G.rowY(row.toFloat())
            val run = if (right) reelProfiles.first() else reelProfiles.last()
            for (step in (if (row == turns.first && !closedBottom) 0 else 1)..10)
                section(run,x0+(x1-x0)*step/10f,y,direction,0f)
            if (row < turns.last) for (step in 1..20) {
                val a = (step*PI/20).toFloat()
                val radius = G.ROW_STEP*.5f
                section(reelProfiles[if (right) step else 20-step],x1+direction*radius*sin(a),y+radius*(1f-cos(a)),
                    direction*cos(a),sin(a))
            }
        }
        if (closedBottom) seal(head,true,0f,1f)
    }

    private fun bank(swapped: Boolean) {
        for (i in 0 until RailWindows.TIME) shaft(i,swapped)
        for (i in 0..RailWindows.TIME) {
            begin(i)
            straight(G.slideArc(i,swapped),G.handleTop(i)+G.SLOT_MARGIN,
                G.handleBottom(i)-G.SLOT_MARGIN,0f,3f)
        }
    }

    fun shafts(swapped: Boolean): MeshModel {
        bank(swapped)
        return model()
    }

    fun foot(index: Int, swapped: Boolean, closedBottom: Boolean): MeshModel {
        outlet(index,swapped,closedBottom)
        return model()
    }

    @JvmOverloads fun rails(swapped: Boolean, closedBottom: Boolean = true): MeshModel {
        bank(swapped)
        for (i in 0 until RailWindows.TIME) outlet(i,swapped,closedBottom)
        return model()
    }

    @JvmOverloads fun timeline(swapped: Boolean, scrolling: Boolean = true, closedBottom: Boolean = true): MeshModel {
        val turns = if (scrolling) (if (closedBottom) 0 else -1)..6 else 0..4
        serpentine(swapped,turns,closedBottom)
        return model()
    }

    @JvmOverloads fun handle(index: Int, length: Float = G.MIN_THUMB_LENGTH): MeshModel {
        localScale = .001f
        begin(index,1)
        // Extend the cylinder only. Each end retains the same rounded profile.
        val radius = G.THUMB_RADIUS
        val straightHalf = length*.5f - radius
        for (step in 0..15) {
            val a = (if (step <= 7) step-7 else step-8) * (PI/14.5).toFloat()
            val h = if (step <= 7) straightHalf else -straightHalf
            for (angle in circle) {
                val nx = cos(a)*cos(angle)
                val ny = -sin(a)
                val nz = cos(a)*sin(angle)
                vertex(radius*nx,h+radius*ny,radius*nz,nx,ny,nz)
            }
            join()
        }
        return model()
    }

    private fun lens(radius: Float) {
        localScale = .001f * radius / 60f
        // A clear rim and a smoked convex lens behind the ivory glyph.
        begin(RailWindows.TIME)
        for (step in 0..40) {
            val a = (step*PI/20).toFloat()
            bend(55f*cos(a),55f*sin(a),0f,-sin(a),cos(a),5f)
        }
        begin(RailWindows.TIME,3)
        val centre = positions.size
        // A shallow paraboloid meets the rolled perimeter. Sample its
        // continuous slope so the highlight follows the eye across the lens.
        vertex(0f,0f,7.5f,0f,0f,1f,0f)
        val sides = 40
        for (ring in 1..6) {
            val start = positions.size
            val f = ring/6f
            val slope = 15f*f/54f
            val nz = 1f/sqrt(1f+slope*slope)
            for (step in 0 until sides) {
                val a = (step*2*PI/sides).toFloat()
                vertex(54f*f*cos(a),54f*f*sin(a),7.5f*(1f-f*f),
                    slope*nz*cos(a),slope*nz*sin(a),nz,f)
                val here = start + step
                val next = start + (step+1)%sides
                if (ring == 1) triangle(centre,here,next)
                else {
                    triangle(here-sides,here,next)
                    triangle(here-sides,next,next-sides)
                }
            }
        }
        begin(RailWindows.TIME,2)
    }

    fun arrow(up: Boolean): MeshModel {
        lens(G.PAGE_RADIUS)
        val sign = if (up) 1f else -1f
        bend(-23f,-10f*sign,14f,.707107f,sign*.707107f,5f)
        bend(0f,13f*sign,14f,1f,0f,6f)
        bend(23f,-10f*sign,14f,.707107f,-sign*.707107f,5f)
        return model()
    }
}

/** Rail controls share a single material and keep non-moving glass in one draw.
 * The time reel can move separately. Rear drag receivers never replace sphere targets. */
internal class GlassRails(parent: Entity, private val swapped: Boolean, private val finish: RailGlass) {
    private val root = child(parent)
    private val timeRail = child(root)
    private val timeEnd = child(timeRail)
    private val timeThrough = child(timeRail)
    private val timeTransform = checkNotNull(timeRail.components[TransformComponent::class.java])
    private var travel = 0f
    private val hits = HashMap<Long,Int>()
    private val physics = PhysicsMaterialResource()
    private val glass = finish.acquire()
    private val graph = finish.graph
    private val models = ArrayList<MeshResource>()
    private val cups = ArrayList<Entity>(RailWindows.TIME)
    private val outlets = ArrayList<Entity>(RailWindows.TIME)
    private val extensions = FloatArray(RailWindows.TIME)
    private class Grip(val node: Entity, val length: Float, val mesh: MeshResource) {
        val transform = checkNotNull(node.components[TransformComponent::class.java])
    }
    private val grips = arrayOfNulls<Grip>(RailWindows.TIME + 1)
    private val slots = ArrayList<Entity>()
    private val targets = Array(RailWindows.PAGE_DOWN + 1) { ArrayList<Entity>() }
    private val enabled = BooleanArray(targets.size)
    private val fractions = FloatArray(RailWindows.TIME + 1) { -1f }
    private var closed = false

    init {
        graph?.setParameter("travel",0f)
        draw(child(root),"Runners",GlassRailMesh().shafts(swapped))
        for (i in 0 until RailWindows.TIME) {
            cups += child(root).also { draw(it,"Cup$i",GlassRailMesh().foot(i,swapped,true)) }
            outlets += child(root).also {
                it.enabled = false
                draw(it,"Outlet$i",GlassRailMesh().foot(i,swapped,false))
            }
        }
        timeThrough.enabled = false
        draw(timeEnd,"TimelineEnd",GlassRailMesh().timeline(swapped,graph != null,true))
        draw(timeThrough,"TimelineThrough",GlassRailMesh().timeline(swapped,graph != null,false))
        // Rear receivers sit behind all sphere colliders. Each upright owns
        // only its 122 mm wide glass and a narrow margin, leaving the gaps
        // for the separate slider entities.
        val columnShape = ShapeResource.createBox(Vector3(
            .002f*G.COLUMN_HIT_HALF,(G.TOP-G.BOTTOM+124f)*.001f,.012f))
        for (i in 0 until RailWindows.TIME) {
            target(i,G.columnArc(i,swapped),(G.TOP+G.BOTTOM)*.5f,78f,columnShape)
        }
        // Cover both curved ends as well as the gaps between rows. At the
        // rear radius the tangent boxes must be slightly wider than the pitch.
        val overhang = (G.ROW_STEP-G.TIME_STEP)*.5f + G.CHANNEL_OUTER
        fun timeShape(width: Float) = ShapeResource.createBox(Vector3(
            .00108f*width,(G.TIME_TOP-G.TIME_BOTTOM+192f)*.001f,.012f))
        val straight = timeShape(G.TIME_STEP)
        val turn = timeShape(G.TIME_STEP+overhang)
        for (col in 0..5) {
            val end = when (col) { 0 -> -.5f*overhang; 5 -> .5f*overhang; else -> 0f }
            val shape = if (end == 0f) straight else turn
            target(RailWindows.TIME,G.timeArc(col,swapped)+end,(G.TIME_TOP+G.TIME_BOTTOM)*.5f,78f,shape)
        }
        for (i in 0..RailWindows.TIME) {
            val arc = G.slideArc(i,swapped)
            val top = G.handleTop(i)
            val bottom = G.handleBottom(i)
            val width = if (i == RailWindows.TIME) 46f else G.SLOT_HALF_WIDTH*2f
            val slot = ShapeResource.createBox(Vector3(width*.001f,G.slotLength(i)*.001f,.006f))
            // Leave the front of the grip clear for gaze and direct pinch.
            slots.add(target(i,arc,(top+bottom)*.5f,14f,slot))
        }
        val pageShape = ShapeResource.createSphere(G.PAGE_RADIUS*.001f)
        for (i in RailWindows.PAGE_UP..RailWindows.PAGE_DOWN) {
            val button = target(i,G.pageArc(swapped),G.pageY(i == RailWindows.PAGE_UP),G.PAGE_RANGE-G.RANGE,pageShape)
            button.components.set(HoverEffectComponent())
            draw(button,"Page$i",GlassRailMesh().arrow(i == RailWindows.PAGE_UP),glass)
        }
    }

    private fun child(parent: Entity) = Entity().also {
        parent.addChild(it)
        it.components.set(TransformComponent())
    }

    private fun draw(entity: Entity, name: String, model: MeshModel, surface: Material = glass) {
        val mesh = MeshResource.createWithMeshModel(model,name="MemoryRail$name")
        models.add(mesh)
        entity.components.set(ModelComponent(mesh,surface))
    }

    private fun target(channel: Int, arc: Float, y: Float, depth: Float, shape: ShapeResource): Entity {
        val entity = child(root)
        val p = G.point(arc,y,depth)
        val half = -.5f*arc/G.RANGE
        entity.components[TransformComponent::class.java]?.apply {
            setPosition(Vector3(.001f*p.x,.001f*p.y,.001f*p.z))
            setQuaternion(Quat(0f,sin(half),0f,cos(half)))
        }
        entity.components.set(CollisionComponent(collisionShape=listOf(shape),physicsMaterial=physics))
        entity.components.set(InteractableComponent())
        hits[entity.id] = channel
        targets[channel].add(entity)
        entity.enabled = false
        return entity
    }

    // A new lane gets a grip on its first overflow. Keep its input entity
    // through resizes and replace both native shapes only when length changes.
    private fun grip(channel: Int, length: Float): Grip {
        val prior = grips[channel]
        if (prior != null && prior.length == length) return prior
        val shape = ShapeResource.createBox(Vector3(
            .002f*G.THUMB_RADIUS,.001f*length,.002f*G.THUMB_RADIUS))
        val node = if (prior == null) {
            target(channel,G.slideArc(channel,swapped),0f,0f,shape).also {
                it.components.set(HoverEffectComponent())
            }
        } else {
            prior.node.components.set(CollisionComponent(collisionShape=listOf(shape),physicsMaterial=physics))
            prior.node
        }
        val mesh = MeshResource.createWithMeshModel(GlassRailMesh().handle(channel,length),
            name="MemoryRailThumb$channel")
        node.components.set(ModelComponent(mesh,glass))
        if (prior != null && prior.mesh.valid) prior.mesh.close()
        return Grip(node,length,mesh).also { grips[channel] = it }
    }

    fun hit(entity: Entity?): Int? {
        if (closed || entity == null) return null
        val i = hits[entity.id] ?: return null
        return i.takeIf { enabled[i] }
    }

    fun isHandle(entity: Entity?): Boolean {
        val channel = hit(entity) ?: return false
        return channel in grips.indices && grips[channel]?.node?.id == entity?.id
    }

    fun isSlot(entity: Entity?): Boolean {
        val channel = hit(entity) ?: return false
        return channel in slots.indices && slots[channel].id == entity?.id
    }

    private fun setAvailable(channel: Int, active: Boolean) {
        if (enabled[channel] == active) return
        enabled[channel] = active
        for (target in targets[channel]) target.enabled = active
    }

    /** Both U-turns and photo balls translate by the same distance. Reuse a
     * two-row periodic mesh instead of regenerating buffers at every drag. */
    fun orientTime(firstRow: Float) {
        if (closed || graph == null || !firstRow.isFinite()) return
        val offset = G.timelineTravel(firstRow) * .001f
        if (offset == travel) return
        travel = offset
        timeTransform.setPosition(Vector3(0f,offset,0f))
        graph?.setParameter("travel",offset)
    }

    private fun bottom(channel: Int, position: Float) {
        if (channel == RailWindows.TIME) {
            val end = G.timeHasFoot(position)
            if (timeEnd.selfEnabled != end) {
                timeThrough.enabled = !end
                timeEnd.enabled = end
            }
            return
        }
        val length = G.outletTravel(position)
        if (extensions[channel] == length) return
        extensions[channel] = length
        // Follow the oldest ball below the window. Extend the straight
        // glass to meet its toe, pivoting at the bottom seam of the shaft.
        val outlet = outlets[channel]
        if (length > 0f) {
            val scale = length/G.OUTLET
            outlet.components[TransformComponent::class.java]?.apply {
                setScaleVector(Vector3(1f,scale,1f))
                setPosition(Vector3(0f,G.BOTTOM*(1f-scale)*.001f,0f))
            }
        }
        outlet.enabled = length > 0f
        val cup = cups[channel]
        if (length < G.OUTLET) {
            cup.components[TransformComponent::class.java]?.setPosition(Vector3(0f,-length*.001f,0f))
            cup.components.set(OpacityControllerComponent(G.cupOpacity(length)))
        }
        cup.enabled = length < G.OUTLET
    }

    // A fractional stop can leave the cup and its short extension visible
    // together. The two time reels still alternate exclusively.
    fun hasBottomAtRest(channel: Int): Boolean {
        if (channel == RailWindows.TIME) {
            check(timeEnd.selfEnabled != timeThrough.selfEnabled) { "Ambiguous time rail end" }
            return timeEnd.selfEnabled
        }
        val length = extensions[channel]
        check(cups[channel].selfEnabled == (length < G.OUTLET) &&
            outlets[channel].selfEnabled == (length > 0f)) { "Invalid rail end on channel $channel" }
        return cups[channel].selfEnabled
    }

    fun update(channel: Int, fraction: Float, maximum: Int, position: Float) {
        if (closed || channel !in 0..RailWindows.TIME) return
        if (position.isFinite()) bottom(channel,position)
        val scrollable = maximum > 0
        val f = if (fraction.isFinite()) fraction.coerceIn(0f,1f) else 0f
        val length = G.handleLength(channel,maximum)
        if (fractions[channel] == f && enabled[channel] == scrollable &&
            (!scrollable || grips[channel]?.length == length)) return
        if (scrollable) {
            val grip = grip(channel,length)
            val p = G.handle(channel,f,swapped,maximum)
            grip.transform.setPosition(Vector3(.001f*p.x,.001f*p.y,.001f*p.z))
        }
        setAvailable(channel,scrollable)
        if (channel == RailWindows.TIME) {
            setAvailable(RailWindows.PAGE_UP,G.pageVisible(true,f,scrollable))
            setAvailable(RailWindows.PAGE_DOWN,G.pageVisible(false,f,scrollable))
        }
        fractions[channel] = f
    }

    fun close() {
        if (closed) return
        closed = true
        hits.clear()
        slots.clear()
        targets.forEach { it.clear() }
        if (root.valid) root.destroy(true)
        for (grip in grips) if (grip != null && grip.mesh.valid) grip.mesh.close()
        grips.fill(null)
        for (mesh in models) if (mesh.valid) mesh.close()
        models.clear()
        finish.release()
    }
}
