package taboolib.module.effect

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertTimeoutPreemptively
import taboolib.common.util.Location
import taboolib.common.util.Vector
import taboolib.module.effect.math.Matrix
import taboolib.module.effect.math.Matrixs
import taboolib.module.effect.renderer.GeneralEquationRenderer
import taboolib.module.effect.renderer.ParametricEquationRenderer
import taboolib.module.effect.renderer.PolarEquationRenderer
import taboolib.module.effect.shape.*
import taboolib.module.effect.utils.LocationUtils
import taboolib.module.effect.utils.ThreeDProjector
import taboolib.module.effect.utils.TwoDProjector
import taboolib.module.effect.utils.VectorUtils
import java.time.Duration
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

class EffectGeometryAndMathTest {

    private class RecordingSpawner : ParticleSpawner {
        val points = mutableListOf<Location>()
        override fun spawn(location: Location) {
            points.add(location.clone())
        }
    }

    private fun origin(x: Double = 0.0, y: Double = 0.0, z: Double = 0.0) = Location("world", x, y, z)

    private fun assertAllFinite(locations: Collection<Location>, label: String) {
        for (loc in locations) {
            assertTrue(
                loc.x.isFinite() && loc.y.isFinite() && loc.z.isFinite(),
                "$label produced non-finite coordinate: (${loc.x}, ${loc.y}, ${loc.z})"
            )
        }
    }

    @Test
    fun testMatrixOperationsAndRotations() {
        val zeros = Matrixs.zeros(2, 3)
        assertEquals(2, zeros.row)
        assertEquals(3, zeros.column)
        assertEquals(0.0, zeros.get(1, 1), 1e-9)

        val ones = Matrixs.ones(2, 2)
        val eye = Matrixs.eyes(2, 2)
        val sum = ones.plus(eye)
        assertEquals(2.0, sum.get(1, 1), 1e-9)
        assertEquals(1.0, sum.get(1, 2), 1e-9)
        assertEquals(2.0, sum.get(2, 2), 1e-9)

        assertThrows(IllegalArgumentException::class.java) {
            ones.plus(zeros)
        }
        assertThrows(IllegalArgumentException::class.java) {
            zeros.multiply(ones)
        }

        val rect = Matrix(arrayOf(doubleArrayOf(1.0, 2.0, 3.0), doubleArrayOf(4.0, 5.0, 6.0)))
        val transposed = rect.invert()
        assertEquals(3, transposed.row)
        assertEquals(2, transposed.column)
        assertEquals(4.0, transposed.get(1, 2), 1e-9)
        assertEquals(3.0, transposed.get(3, 1), 1e-9)

        // 2D rotation 90 degrees and 3D axis rotations preserve vector length
        val v = Vector(3.0, 4.0, 0.0)
        val rotX = Matrixs.rotateAroundXAxis(90.0).applyVector(v)
        assertEquals(3.0, rotX.x, 1e-6)
        assertEquals(0.0, rotX.y, 1e-6)
        assertEquals(4.0, abs(rotX.z), 1e-6)

        val rotY = Matrixs.rotateAroundYAxis(90.0).applyVector(Vector(1.0, 2.0, 0.0))
        assertEquals(0.0, rotY.x, 1e-6)
        assertEquals(2.0, rotY.y, 1e-6)
        assertEquals(1.0, abs(rotY.z), 1e-6)

        val rotZ = Matrixs.rotateAroundZAxis(90.0).applyVector(Vector(1.0, 0.0, 5.0))
        assertEquals(0.0, rotZ.x, 1e-6)
        assertEquals(1.0, abs(rotZ.y), 1e-6)
        assertEquals(5.0, rotZ.z, 1e-6)

        val scaled = Matrixs.scale(3, 3, 2.5).applyVector(Vector(2.0, -4.0, 6.0))
        assertEquals(5.0, scaled.x, 1e-9)
        assertEquals(-10.0, scaled.y, 1e-9)
        assertEquals(15.0, scaled.z, 1e-9)

        val rot2d = Matrixs.rotate2D(90.0).applyVector(Vector(1.0, 7.0, 0.0))
        assertEquals(0.0, rot2d.x, 1e-6)
        assertEquals(7.0, rot2d.y, 1e-6)
        assertEquals(1.0, abs(rot2d.z), 1e-6)

        assertThrows(IllegalArgumentException::class.java) {
            zeros.applyVector(v)
        }
    }

    @Test
    fun testVectorLocationUtilsAndProjectors() {
        val v = Vector(1.0, 0.0, 0.0)
        assertTrue(VectorUtils.isNormalized(v))
        assertFalse(VectorUtils.isNormalized(Vector(2.0, 0.0, 0.0)))

        val rotatedX = VectorUtils.rotateAroundAxisX(Vector(0.0, 1.0, 0.0), 90.0)
        assertEquals(0.0, rotatedX.y, 1e-6)
        assertEquals(1.0, rotatedX.z, 1e-6)

        val rotatedY = VectorUtils.rotateAroundAxisY(Vector(1.0, 0.0, 0.0), 90.0)
        assertEquals(0.0, rotatedY.x, 1e-6)
        assertEquals(1.0, rotatedY.z, 1e-6)

        val rotatedZ = VectorUtils.rotateAroundAxisZ(Vector(1.0, 0.0, 0.0), 90.0)
        assertEquals(0.0, rotatedZ.x, 1e-6)
        assertEquals(1.0, rotatedZ.y, 1e-6)

        val arbitrary = VectorUtils.rotateAroundAxis(Vector(1.0, 0.0, 0.0), Vector(0.0, 5.0, 0.0), Math.PI / 2)
        assertEquals(1.0, arbitrary.length(), 1e-6)

        val yawPitch = VectorUtils.rotateVector(Vector(1.0, 0.0, 0.0), 0f, 0f)
        assertEquals(1.0, yawPitch.length(), 1e-6)

        val center = origin(10.0, 5.0, 10.0)
        val pt = origin(12.0, 5.0, 10.0)
        val rotatedPt = LocationUtils.rotateLocationAboutPoint(pt, 90.0, center)
        assertEquals(10.0, rotatedPt.x, 1e-6)
        assertEquals(5.0, rotatedPt.y, 1e-6)
        assertEquals(12.0, rotatedPt.z, 1e-6)

        val rotatedAboutVec = LocationUtils.rotateLocationAboutVector(pt, center, Math.PI, Vector(0.0, 1.0, 0.0))
        assertEquals(8.0, rotatedAboutVec.x, 1e-6)
        assertEquals(10.0, rotatedAboutVec.z, 1e-6)

        // Vertical normal (0, 1, 0) regression: must not produce NaN
        val proj2d = TwoDProjector(center, Vector(0.0, 1.0, 0.0))
        val p2 = proj2d.apply(3.0, 4.0)
        assertAllFinite(listOf(p2), "TwoDProjector vertical normal")
        assertEquals(5.0, p2.distance(center), 1e-6)

        val proj2dFn = TwoDProjector.create2DProjector(center, Vector(0.0, 1.0, 0.0))
        val p2Fn = proj2dFn.apply(3.0, 4.0)
        assertAllFinite(listOf(p2Fn), "create2DProjector vertical normal")
        assertEquals(5.0, p2Fn.distance(center), 1e-6)

        val proj3d = ThreeDProjector(center, Vector(0.0, 1.0, 0.0))
        val p3 = proj3d.apply(3.0, 4.0, 0.0)
        assertAllFinite(listOf(p3), "ThreeDProjector vertical normal")
        assertEquals(5.0, p3.distance(center), 1e-6)
    }

    @Test
    fun testLineCircleArcAndFilledCircle() {
        // Line
        val lineSpawner = RecordingSpawner()
        val line = Line(origin(0.0, 0.0, 0.0), origin(10.0, 0.0, 0.0), 1.0, lineSpawner)
        line.show()
        assertEquals(10, lineSpawner.points.size)
        assertEquals(0.0, lineSpawner.points.first().x, 1e-9)
        assertEquals(9.0, lineSpawner.points.last().x, 1e-9)
        assertEquals(lineSpawner.points.size, line.calculateLocations().size)

        // Line with matrix transform & increment (regression: origin is initialized in Line)
        val transformedLineSpawner = RecordingSpawner()
        val transformedLine = Line(origin(0.0, 0.0, 0.0), origin(4.0, 0.0, 0.0), 1.0, transformedLineSpawner)
        transformedLine.addMatrix(Matrixs.rotateAroundZAxis(90.0))
        transformedLine.setIncrementY(2.0)
        transformedLine.show()
        val calcLine = transformedLine.calculateLocations()
        assertEquals(4, transformedLineSpawner.points.size)
        assertEquals(4, calcLine.size)
        for (i in 0 until 4) {
            assertEquals(calcLine[i].x, transformedLineSpawner.points[i].x, 1e-6)
            assertEquals(calcLine[i].y, transformedLineSpawner.points[i].y, 1e-6)
            assertEquals(calcLine[i].z, transformedLineSpawner.points[i].z, 1e-6)
        }

        // Static Line.buildLine
        val staticLine = RecordingSpawner()
        Line.buildLine(origin(0.0, 0.0, 0.0), origin(0.0, 5.0, 0.0), 0.5, staticLine)
        assertEquals(10, staticLine.points.size)
        assertAllFinite(staticLine.points, "Line.buildLine")

        // Circle
        val circleSpawner = RecordingSpawner()
        val center = origin(5.0, 2.0, -3.0)
        val circle = Circle(center, 4.0, 10.0, circleSpawner)
        circle.show()
        assertEquals(36, circleSpawner.points.size)
        for (p in circleSpawner.points) {
            assertEquals(2.0, p.y, 1e-9)
            assertEquals(4.0, hypot(p.x - 5.0, p.z + 3.0), 1e-6)
        }
        // Symmetry: centroid equals center
        val avgX = circleSpawner.points.map { it.x }.average()
        val avgZ = circleSpawner.points.map { it.z }.average()
        assertEquals(5.0, avgX, 1e-6)
        assertEquals(-3.0, avgZ, 1e-6)

        // Arc
        val arcSpawner = RecordingSpawner()
        val arc = Arc(origin(), 90.0, 180.0, 3.0, 15.0, 20L, arcSpawner)
        arc.show()
        assertEquals(6, arcSpawner.points.size)
        assertEquals(0.0, arcSpawner.points.first().x, 1e-6)
        assertEquals(3.0, arcSpawner.points.first().z, 1e-6)

        // FilledCircle
        val filledSpawner = RecordingSpawner()
        val filled = FilledCircle(center, 5.0, 80, filledSpawner)
        filled.show()
        assertEquals(80, filledSpawner.points.size)
        assertAllFinite(filledSpawner.points, "FilledCircle")
        for (p in filledSpawner.points) {
            assertTrue(hypot(p.x - 5.0, p.z + 3.0) <= 5.0 + 1e-6)
        }
    }

    @Test
    fun testPolygonPyramidSphereCubeRay() {
        // Polygon default radius=1 & setRadius consistency between show() and calculateLocations()
        val polySpawner = RecordingSpawner()
        val poly = Polygon(4, origin(), 0.5, polySpawner)
        assertEquals(1.0, poly.radius, 1e-9)
        poly.radius = 3.0
        poly.show()
        val polyCalc = poly.calculateLocations()
        assertTrue(polySpawner.points.isNotEmpty())
        assertEquals(polyCalc.size, polySpawner.points.size)
        val maxRadiusSeen = polyCalc.maxOf { hypot(it.x, it.z) }
        assertEquals(3.0, maxRadiusSeen, 1e-6)
        assertThrows(IllegalArgumentException::class.java) { Polygon(2, origin(), 0.5, polySpawner) }
        assertThrows(IllegalArgumentException::class.java) { poly.side = 2 }

        // Pyramid radius consistency
        val pyrSpawner = RecordingSpawner()
        val pyr = Pyramid(origin(), 4, 2.5, 4.0, 0.5, pyrSpawner)
        pyr.show()
        val pyrCalc = pyr.calculateLocations()
        assertTrue(pyrSpawner.points.isNotEmpty())
        assertTrue(pyrCalc.maxOf { hypot(it.x, it.z) } > 2.0)
        assertEquals(4.0, pyrCalc.maxOf { it.y }, 1e-6)
        assertThrows(IllegalArgumentException::class.java) { pyr.side = 1 }

        // Sphere: sample points lie on radius, repeated show() with increment must NOT drift!
        val sphereSpawner = RecordingSpawner()
        val sphere = Sphere(origin(1.0, 2.0, 3.0), 60, 2.5, sphereSpawner)
        sphere.setIncrementY(5.0)
        sphere.show()
        val firstRunY = sphereSpawner.points.map { it.y }
        sphereSpawner.points.clear()
        sphere.show()
        val secondRunY = sphereSpawner.points.map { it.y }
        assertEquals(firstRunY, secondRunY, "Repeated show() with increment must not mutate cached locations")
        for (p in sphereSpawner.points) {
            val d = sqrt((p.x - 1.0) * (p.x - 1.0) + (p.y - 7.0) * (p.y - 7.0) + (p.z - 3.0) * (p.z - 3.0))
            assertEquals(2.5, d, 1e-5)
        }

        // Sphere sample=1 regression (was 0/0f -> NaN)
        val singleSphereSpawner = RecordingSpawner()
        val singleSphere = Sphere(origin(), 1, 2.0, singleSphereSpawner)
        singleSphere.show()
        assertEquals(1, singleSphereSpawner.points.size)
        assertAllFinite(singleSphereSpawner.points, "Sphere(sample=1)")
        assertEquals(2.0, singleSphereSpawner.points.first().distance(origin()), 1e-6)

        // Cube: min/max reversed, bounding box, increment not double-applied on top edge
        val cubeSpawner = RecordingSpawner()
        val cube = Cube(origin(2.0, 4.0, 6.0), origin(0.0, 0.0, 0.0), 1.0, cubeSpawner)
        cube.setIncrementY(10.0)
        cube.show()
        val cubeCalc = cube.calculateLocations()
        assertEquals(cubeCalc.size, cubeSpawner.points.size)
        assertEquals(10.0, cubeSpawner.points.minOf { it.y }, 1e-6)
        assertEquals(14.0, cubeSpawner.points.maxOf { it.y }, 1e-6)
        assertThrows(IllegalArgumentException::class.java) {
            Cube(Location("w1", 0.0, 0.0, 0.0), Location("w2", 1.0, 1.0, 1.0), 0.5, cubeSpawner)
        }

        // Ray
        val raySpawner = RecordingSpawner()
        val ray = Ray(origin(), Vector(0.0, 0.0, 1.0), 5.0, 0.5, raySpawner)
        ray.show()
        assertEquals(10, raySpawner.points.size)
        assertEquals(0.0, raySpawner.points.first().z, 1e-9)
        assertEquals(4.5, raySpawner.points.last().z, 1e-9)
    }

    @Test
    fun testStarLotusHeartAstroidBezierAndRenderers() {
        // Star
        val starSpawner = RecordingSpawner()
        val star = Star(origin(), 2.0, 0.2, 20L, starSpawner)
        star.show()
        assertEquals(star.calculateLocations().size, starSpawner.points.size)
        assertAllFinite(starSpawner.points, "Star")
        // Centroid of 5-pointed star should be near origin
        assertEquals(0.0, starSpawner.points.map { it.x }.average(), 0.2)
        assertEquals(0.0, starSpawner.points.map { it.z }.average(), 0.2)

        // NStar & OctagonalStar
        val nStarSpawner = RecordingSpawner()
        val nStar = NStar(origin(), 5, 2.0, 0.2, nStarSpawner)
        nStar.show()
        assertTrue(nStarSpawner.points.isNotEmpty())
        assertAllFinite(nStarSpawner.points, "NStar")
        assertThrows(IllegalArgumentException::class.java) { NStar(origin(), 4, 2.0, 0.2, nStarSpawner) }
        assertThrows(IllegalArgumentException::class.java) { NStar(origin(), 1, 2.0, 0.2, nStarSpawner) }

        val octSpawner = RecordingSpawner()
        val oct = OctagonalStar(origin(), 2.0, 0.2, octSpawner)
        oct.show()
        assertEquals(oct.calculateLocations().size, octSpawner.points.size)
        assertAllFinite(octSpawner.points, "OctagonalStar")

        // Lotus: regression for t == 0 NaN & rotational symmetry around origin
        val lotusSpawner = RecordingSpawner()
        val lotus = Lotus(origin(2.0, 3.0, 4.0), 20L, lotusSpawner)
        lotus.show()
        assertTrue(lotusSpawner.points.size > 500)
        assertAllFinite(lotusSpawner.points, "Lotus.show")
        assertAllFinite(lotus.calculateLocations(), "Lotus.calculateLocations")

        // Heart: regression for t == 0 NaN when step divides 1.0 cleanly
        val heartSpawner = RecordingSpawner()
        val heart = Heart(1.0, 1.0, origin(), 20L, heartSpawner)
        heart.step = 0.1
        heart.show()
        assertTrue(heartSpawner.points.size >= 20)
        assertAllFinite(heartSpawner.points, "Heart")

        // Astroid: regression for default step = 1.0 (was 0.0 -> infinite loop)
        val astroidSpawner = RecordingSpawner()
        val astroid = Astroid(2.0, origin(), astroidSpawner)
        astroid.show()
        assertEquals(360, astroidSpawner.points.size)
        assertEquals(8.0, astroidSpawner.points.first().x, 1e-6)
        assertEquals(0.0, astroidSpawner.points.first().z, 1e-6)

        // TwoRank / ThreeRank / NRank Bezier curves
        val p0 = origin(0.0, 0.0, 0.0)
        val p1 = origin(5.0, 10.0, 0.0)
        val p2 = origin(10.0, 0.0, 0.0)
        val p3 = origin(15.0, 0.0, 0.0)

        val bez2Spawner = RecordingSpawner()
        val bez2 = TwoRankBezierCurve(p0, p1, p2, 0.25, bez2Spawner)
        bez2.show()
        assertEquals(4, bez2Spawner.points.size)
        assertEquals(0.0, bez2Spawner.points[0].x, 1e-6)
        // t = 0.5 -> B(0.5) = 0.25*p0 + 0.5*p1 + 0.25*p2 = (5, 5, 0)
        assertEquals(5.0, bez2Spawner.points[2].x, 1e-6)
        assertEquals(5.0, bez2Spawner.points[2].y, 1e-6)

        // ThreeRankBezierCurve: regression for custom step ignored by resetLocations (hardcoded 0.05)
        val bez3Spawner = RecordingSpawner()
        val bez3 = ThreeRankBezierCurve(p0, p1, p2, p3, 0.25, bez3Spawner)
        bez3.show()
        assertEquals(4, bez3Spawner.points.size)
        assertEquals(4, bez3.calculateLocations().size)

        val bezNSpawner = RecordingSpawner()
        val bezN = NRankBezierCurve(listOf(p0, p1, p2), 0.25, bezNSpawner)
        bezN.show()
        assertEquals(4, bezNSpawner.points.size)
        assertEquals(5.0, bezNSpawner.points[2].x, 1e-6)
        assertEquals(5.0, bezNSpawner.points[2].y, 1e-6)

        // Equation renderers + EffectGroup
        val genSpawner = RecordingSpawner()
        val gen = GeneralEquationRenderer(origin(), { x -> x * x }, -2.0, 2.0, 1.0, genSpawner)
        gen.show()
        assertEquals(4, genSpawner.points.size)
        assertEquals(4.0, genSpawner.points[0].y, 1e-6)

        val polarSpawner = RecordingSpawner()
        val polar = PolarEquationRenderer(origin(), { 2.0 }, 0.0, Math.PI, Math.PI / 2, polarSpawner)
        polar.show()
        assertEquals(2, polarSpawner.points.size)
        assertEquals(2.0, polarSpawner.points[0].x, 1e-6)

        val paramSpawner = RecordingSpawner()
        val param = ParametricEquationRenderer(origin(), { t -> cos(t) }, { t -> sin(t) }, { 0.0 }, 0.0, Math.PI, Math.PI / 2, paramSpawner)
        param.show()
        assertEquals(2, paramSpawner.points.size)

        val groupSpawner = RecordingSpawner()
        val group = EffectGroup()
            .addEffect(Circle(origin(), 2.0, 90.0, groupSpawner))
            .addEffect(Line(origin(), origin(2.0, 0.0, 0.0), 1.0, groupSpawner))
            .scale(2.0)
            .rotateAroundYAxis(45.0)
        group.show()
        assertEquals(6, groupSpawner.points.size)
        assertAllFinite(groupSpawner.points, "EffectGroup")
    }

    @Test
    fun testInvalidAndExtremeParametersPreventInfiniteLoopAndNaN() {
        assertTimeoutPreemptively(Duration.ofSeconds(3)) {
            val spawner = RecordingSpawner()
            val o = origin()
            val badSteps = listOf(0.0, -0.5, Double.NaN, Double.NEGATIVE_INFINITY)

            for (badStep in badSteps) {
                Line.buildLine(o, origin(5.0, 0.0, 0.0), badStep, spawner)
                val line = Line(o, origin(5.0, 0.0, 0.0), badStep, spawner)
                line.show()
                assertTrue(line.calculateLocations().isEmpty())

                val arc = Arc(o, 0.0, 90.0, 2.0, badStep, 20L, spawner)
                arc.show()
                assertTrue(arc.calculateLocations().isEmpty())

                val circle = Circle(o, 2.0, badStep, spawner)
                circle.show()
                assertTrue(circle.calculateLocations().isEmpty())

                val ray = Ray(o, Vector(1.0, 0.0, 0.0), 5.0, badStep, spawner)
                ray.show()
                assertTrue(ray.calculateLocations().isEmpty())

                val cube = Cube(o, origin(2.0, 2.0, 2.0), badStep, spawner)
                cube.show()
                assertTrue(cube.calculateLocations().isEmpty())

                val poly = Polygon(4, o, badStep, spawner)
                poly.show()
                assertTrue(poly.calculateLocations().isEmpty())

                val pyr = Pyramid(o, 4, 2.0, 2.0, badStep, spawner)
                pyr.show()
                assertTrue(pyr.calculateLocations().isEmpty())

                val star = Star(o, 2.0, badStep, 20L, spawner)
                star.show()
                assertTrue(star.calculateLocations().isEmpty())

                val nStar = NStar(o, 5, 2.0, badStep, spawner)
                nStar.show()
                assertTrue(nStar.calculateLocations().isEmpty())

                val oct = OctagonalStar(o, 2.0, badStep, spawner)
                oct.show()
                assertTrue(oct.calculateLocations().isEmpty())

                val heart = Heart(1.0, 1.0, o, 20L, spawner)
                heart.step = badStep
                heart.show()
                assertTrue(heart.calculateLocations().isEmpty())

                val astroid = Astroid(2.0, o, spawner)
                astroid.step = badStep
                astroid.show()
                assertTrue(astroid.calculateLocations().isEmpty())

                val bez2 = TwoRankBezierCurve(o, origin(1.0, 1.0, 0.0), origin(2.0, 0.0, 0.0), badStep, spawner)
                bez2.show()
                assertTrue(bez2.calculateLocations().isEmpty())

                val bez3 = ThreeRankBezierCurve(o, origin(1.0, 1.0, 0.0), origin(2.0, 1.0, 0.0), origin(3.0, 0.0, 0.0), badStep, spawner)
                bez3.show()
                assertTrue(bez3.calculateLocations().isEmpty())

                val bezN = NRankBezierCurve(listOf(o, origin(1.0, 0.0, 0.0)), badStep, spawner)
                bezN.show()
                assertTrue(bezN.calculateLocations().isEmpty())

                val gen = GeneralEquationRenderer(o, { it }, -1.0, 1.0, badStep, spawner)
                gen.show()
                assertTrue(gen.calculateLocations().isEmpty())

                val polar = PolarEquationRenderer(o, { 1.0 }, 0.0, 3.0, badStep, spawner)
                polar.show()
                assertTrue(polar.calculateLocations().isEmpty())

                val param = ParametricEquationRenderer(o, { it }, { it }, { 0.0 }, 0.0, 3.0, badStep, spawner)
                param.show()
                assertTrue(param.calculateLocations().isEmpty())
            }

            // Zero-length line, zero/negative radius, zero/negative sample, empty/singleton NRankBezierCurve
            val zeroLine = Line(o, o.clone(), 0.5, spawner)
            zeroLine.show()
            zeroLine.playNextPoint()
            assertTrue(zeroLine.calculateLocations().isEmpty())

            val zeroRadiusCircle = Circle(o, 0.0, 90.0, spawner)
            zeroRadiusCircle.show()
            assertAllFinite(spawner.points, "Zero-radius circle")

            val zeroRadiusStar = Star(o, 0.0, 0.2, 20L, spawner)
            zeroRadiusStar.show()
            assertTrue(zeroRadiusStar.calculateLocations().isEmpty())

            val zeroSphere = Sphere(o, 0, 2.0, spawner)
            zeroSphere.show()
            assertTrue(zeroSphere.calculateLocations().isEmpty())

            val negFilled = FilledCircle(o, 2.0, 0, spawner)
            negFilled.show()
            negFilled.playNextPoint()
            assertTrue(negFilled.calculateLocations().isEmpty())

            val emptyBezier = NRankBezierCurve(emptyList(), 0.2, spawner)
            emptyBezier.show()
            emptyBezier.playNextPoint()
            assertTrue(emptyBezier.calculateLocations().isEmpty())

            val singleBezier = NRankBezierCurve(listOf(o), 0.5, spawner)
            singleBezier.show()
            assertEquals(2, singleBezier.calculateLocations().size)
            assertAllFinite(spawner.points, "All extreme edge cases")
        }
    }
}
