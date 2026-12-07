package taboolib.module.effect.shape;

import kotlin.Unit;
import taboolib.common.util.Location;
import taboolib.common.util.Vector;
import taboolib.module.effect.ParticleObj;
import taboolib.module.effect.ParticleSpawner;
import taboolib.module.effect.Playable;
import taboolib.module.effect.utils.VectorUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 表示一个星星
 *
 * @author Zoyn
 */
public class Star extends ParticleObj implements Playable {

    private final double radius;
    private final double step;

    private final double length;
    private int currentSide = 1;
    private double currentStep = 0;

    private Vector changeableStart;
    private Location changeableEnd;

    public Star(Location origin, ParticleSpawner spawner) {
        this(origin, 1, 0.05, 20L, spawner);
    }

    public Star(Location origin, double radius, double step, long period, ParticleSpawner spawner) {
        super(spawner);
        setOrigin(origin);
        setPeriod(period);
        this.radius = radius;
        this.step = step;

        // 每条线的长度（圆内接正五角星弦长 2 * r * sin(72°) = 2 * r * cos(18°)）
        this.length = Math.cos(Math.toRadians(18)) * radius * 2;

        changeableStart = new Vector(1, 0, 0);
        // 转弧度制
        final double radians = Math.toRadians(72 * 2);
        final double x = radius * Math.cos(radians);
        final double y = 0D;
        final double z = radius * Math.sin(radians);
        changeableEnd = getOrigin().clone().add(x, y, z);
    }

    @Override
    public List<Location> calculateLocations() {
        List<Location> points = new ArrayList<>();
        if (step <= 0 || !Double.isFinite(step) || radius <= 0 || !Double.isFinite(radius)) {
            return points;
        }
        double x = radius * Math.cos(Math.toRadians(72));
        double z = radius * Math.sin(Math.toRadians(72));

        double x2 = radius * Math.cos(Math.toRadians(72 * 3));
        double z2 = radius * Math.sin(Math.toRadians(72 * 3));

        Vector START = new Vector(x2 - x, 0, z2 - z);
        START.normalize();
        Location end = getOrigin().clone().add(x, 0, z);

        for (int i = 1; i <= 5; i++) {
            for (double j = 0; j < length; j += step) {
                Vector vectorTemp = START.clone().multiply(j);
                Location spawnLocation = end.clone().add(vectorTemp);

                points.add(spawnLocation);
            }
            Vector vectorTemp = START.clone().multiply(length);
            end = end.clone().add(vectorTemp);

            VectorUtils.rotateAroundAxisY(START, 144);
        }
        // 做一个对 Matrix 和 Increment 的兼容
        return points.stream().map(location -> {
            Location showLocation = location;
            if (hasMatrix()) {
                Vector v = new Vector(location.getX() - getOrigin().getX(), location.getY() - getOrigin().getY(), location.getZ() - getOrigin().getZ());
                Vector changed = getMatrix().applyVector(v);

                showLocation = getOrigin().clone().add(changed);
            }

            showLocation.add(getIncrementX(), getIncrementY(), getIncrementZ());
            return showLocation;
        }).collect(Collectors.toList());
    }

    @Override
    public void show() {
        if (step <= 0 || !Double.isFinite(step) || radius <= 0 || !Double.isFinite(radius)) {
            return;
        }
        double x = radius * Math.cos(Math.toRadians(72));
        double z = radius * Math.sin(Math.toRadians(72));

        double x2 = radius * Math.cos(Math.toRadians(72 * 3));
        double z2 = radius * Math.sin(Math.toRadians(72 * 3));

        Vector START = new Vector(x2 - x, 0, z2 - z);
        START.normalize();
        Location end = getOrigin().clone().add(x, 0, z);

        for (int i = 1; i <= 5; i++) {
            for (double j = 0; j < length; j += step) {
                Vector vectorTemp = START.clone().multiply(j);
                Location spawnLocation = end.clone().add(vectorTemp);

                spawnParticle(spawnLocation);
            }
            Vector vectorTemp = START.clone().multiply(length);
            end = end.clone().add(vectorTemp);

            VectorUtils.rotateAroundAxisY(START, 144);
        }
    }

    @Override
    public void play() {
        if (step <= 0 || !Double.isFinite(step) || radius <= 0 || !Double.isFinite(radius)) {
            return;
        }
        submitTask(false, false, 0, getPeriod(), platformTask -> {
            // 进行关闭
            if (currentSide >= 6) {
                platformTask.cancel();
                return Unit.INSTANCE;
            }
            playNextPoint();
            return Unit.INSTANCE;
        });
    }

    @Override
    public void playNextPoint() {
        Vector vectorTemp = changeableStart.clone().multiply(currentStep);
        Location spawnLocation = changeableEnd.clone().add(vectorTemp);

        spawnParticle(spawnLocation);
        currentStep += step;

        if (currentStep >= length) {
            // 切换到下一条边开始
            currentSide += 1;
            currentStep = 0;

            vectorTemp = changeableStart.clone().multiply(length);
            changeableEnd = changeableEnd.clone().add(vectorTemp);

            // 由于 play 的向量是不需要重置的, 因此可以一直旋转 144 然后画线即可
            VectorUtils.rotateAroundAxisY(changeableStart, 144);
        }
    }
}
