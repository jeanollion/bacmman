package bacmman.processing;

import bacmman.data_structure.Spot;
import bacmman.image.BoundingBox;
import bacmman.image.ImageFloat;
import bacmman.image.SimpleBoundingBox;
import bacmman.processing.gaussian_fit.GaussianFit;
import bacmman.utils.geom.Point;
import org.junit.Test;

import java.util.*;

import static org.junit.Assert.*;

/**
 * Gaussian fit: clusters of peaks fitted together, accuracy of isolated and co-fitted spots
 */
public class GaussianFitTest {

    @Test
    public void clusters() {
        // a and c are far apart but both close to b: one cluster; d is close to e only (merge of clusters formed in different orders)
        Point a = new Point(0, 0), b = new Point(4, 0), c = new Point(8, 0), d = new Point(30, 0), e = new Point(33, 0), f = new Point(60, 0), g = new Point(20, 20), h = new Point(16, 20), i = new Point(24, 20);
        List<Point> peaks = Arrays.asList(a, c, d, b, e, f, g, h, i);
        List<Set<Point>> clusters = GaussianFit.getClusters(peaks, 5);
        assertEquals(3, clusters.size());
        Set<Point> all = new HashSet<>();
        for (Set<Point> cl : clusters) for (Point p : cl) assertTrue("each point in a single cluster", all.add(p));
        assertTrue(clusters.contains(new HashSet<>(Arrays.asList(a, b, c))));
        assertTrue(clusters.contains(new HashSet<>(Arrays.asList(d, e))));
        assertTrue(clusters.contains(new HashSet<>(Arrays.asList(g, h, i))));
        assertFalse("isolated point: not a cluster", all.contains(f));
        // chain merged through the last point: two clusters formed first, then joined
        Point p1 = new Point(0, 50), p2 = new Point(3, 50), p3 = new Point(12, 50), p4 = new Point(15, 50), p5 = new Point(7.5f, 50);
        List<Set<Point>> chain = GaussianFit.getClusters(Arrays.asList(p1, p2, p3, p4, p5), 5);
        assertEquals(1, chain.size());
        assertEquals(5, chain.get(0).size());
    }

    static ImageFloat spots(int size, double[]... spots) {
        ImageFloat im = new ImageFloat("", size, size, 1);
        BoundingBox.loop(new SimpleBoundingBox(im), (x, y, z) -> {
            double v = 10;
            for (double[] s : spots) v += s[3] * Math.exp(-((x - s[0]) * (x - s[0]) + (y - s[1]) * (y - s[1])) / (2 * s[2] * s[2]));
            im.setPixel(x, y, z, v);
        });
        return im;
    }

    @Test
    public void fitIsolatedAndCluster() {
        double[][] truth = {{15.3, 15.6, 1.5, 100}, {19.7, 16.2, 2, 80}, {40.2, 40.4, 1.8, 120}}; // first two: co-fitted
        ImageFloat im = spots(60, truth);
        List<Point> peaks = new ArrayList<>();
        for (double[] t : truth) peaks.add(new Point(Math.round(t[0]), Math.round(t[1]), 0));
        GaussianFit.GaussianFitConfig config = new GaussianFit.GaussianFitConfig(2, 2, true).setMaxCenterDisplacement(1.5).setFittingBoxRadius(5).setCoFitDistance(5); // as SpotSegmenter (typical sigma 2)
        long t0 = System.currentTimeMillis();
        Map<Point, double[]> fit = GaussianFit.run(im, peaks, config, null, false);
        long t1 = System.currentTimeMillis();
        assertEquals(3, fit.size());
        for (int i = 0; i<truth.length; ++i) {
            Spot s = GaussianFit.spotMapper.apply(fit.get(peaks.get(i)), false, im);
            assertEquals("x of spot " + i, truth[i][0], s.getCenter().get(0), 0.05);
            assertEquals("y of spot " + i, truth[i][1], s.getCenter().get(1), 0.05);
            assertEquals("radius (sigma x sqrt 2) of spot " + i, truth[i][2] * Math.sqrt(2), s.getRadius(), 0.05);
            assertEquals("amplitude of spot " + i, truth[i][3], s.getIntensity(), 1);
        }
        System.out.println("fit of 3 spots (2 co-fitted): " + (t1 - t0) + "ms");
    }

    /** dense cluster (many close peaks): fitted jointly, timing printed */
    @Test
    public void denseCluster() {
        List<double[]> truth = new ArrayList<>();
        Random r = new Random(1);
        for (int i = 0; i<12; ++i) truth.add(new double[]{10 + 3.5 * i + r.nextDouble(), 30 + 3 * r.nextDouble(), 1.5 + 0.5 * r.nextDouble(), 50 + 50 * r.nextDouble()});
        ImageFloat im = spots(80, truth.toArray(new double[0][]));
        List<Point> peaks = new ArrayList<>();
        for (double[] t : truth) peaks.add(new Point(Math.round(t[0]), Math.round(t[1]), 0));
        GaussianFit.GaussianFitConfig config = new GaussianFit.GaussianFitConfig(2, 2, true).setMaxCenterDisplacement(1.5).setFittingBoxRadius(5).setCoFitDistance(5); // as SpotSegmenter (typical sigma 2)
        assertEquals("a single chained cluster", 1, GaussianFit.getClusters(peaks, config.coFitDistance).size());
        long t0 = System.currentTimeMillis();
        Map<Point, double[]> fit = GaussianFit.run(im, peaks, config, null, false);
        long t1 = System.currentTimeMillis();
        assertEquals(truth.size(), fit.size());
        int good = 0;
        for (int i = 0; i<truth.size(); ++i) {
            Spot s = GaussianFit.spotMapper.apply(fit.get(peaks.get(i)), false, im);
            if (Math.abs(s.getCenter().get(0) - truth.get(i)[0]) < 0.2 && Math.abs(s.getCenter().get(1) - truth.get(i)[1]) < 0.2) ++good;
        }
        System.out.println("fit of a cluster of " + truth.size() + " peaks: " + (t1 - t0) + "ms, " + good + " centers within 0.2 pixel");
        assertTrue(good >= truth.size() - 1);
    }
}
