package com.sven.cardesk.order;

/**
 * 表示一个二维仿射变换（3x3 矩阵）：
 *
 * <pre>
 *     / a c e \
 *     | b d f |
 *     \ 0 0 1 /
 * </pre>
 * <p>
 * 或者，在增加一个 z 轴后，表示为一个 4x4 矩阵：
 *
 * <pre>
 *     / a c 0 e \
 *     | b d 0 f |
 *     | 0 0 1 0 |
 *     \ 0 0 0 1 /
 * </pre>
 */
public class AffineMatrix {

    private final double a, b, c, d, e, f;

    /**
     * 单位矩阵。
     */
    public static final AffineMatrix IDENTITY = new AffineMatrix(1, 0, 0, 1, 0, 0);

    /**
     * 创建一个新的矩阵：
     *
     * <pre>
     *     / a c e \
     *     | b d f |
     *     \ 0 0 1 /
     * </pre>
     */
    public AffineMatrix(double a, double b, double c, double d, double e, double f) {
        this.a = a;
        this.b = b;
        this.c = c;
        this.d = d;
        this.e = e;
        this.f = f;
    }

    @Override
    public String toString() {
        return "[" + a + ", " + c + ", " + e + "; " + b + ", " + d + ", " + f + "]";
    }

    /**
     * 返回一个将规范化设备坐标（NDC）转换为像素坐标的矩阵。
     *
     * @param size 目标尺寸
     * @return 变换矩阵
     */
    public static AffineMatrix ndcFromPixels(Size size) {
        double w = size.getWidth();
        double h = size.getHeight();
        return new AffineMatrix(1 / w, 0, 0, -1 / h, 0, 1);
    }

    /**
     * 返回一个将像素坐标转换为规范化设备坐标（NDC）的矩阵。
     *
     * @param size 源尺寸
     * @return 变换矩阵
     */
    public static AffineMatrix ndcToPixels(Size size) {
        double w = size.getWidth();
        double h = size.getHeight();
        return new AffineMatrix(w, 0, 0, -h, 0, h);
    }

    /**
     * 对点应用该变换（{@code this} 应是通过 {@link #ndcToPixels(Size)} 转换到像素坐标系的矩阵）。
     *
     * @param point 源点
     * @return 转换后的点
     */
    public Point apply(Point point) {
        int x = point.getX();
        int y = point.getY();
        int xx = (int) (a * x + c * y + e);
        int yy = (int) (b * x + d * y + f);
        return new Point(xx, yy);
    }

    /**
     * 计算 <code>this * rhs</code>。
     *
     * @param rhs 要相乘的矩阵
     * @return 乘积
     */
    public AffineMatrix multiply(AffineMatrix rhs) {
        if (rhs == null) {
            // 为了使用方便
            return this;
        }

        double aa = this.a * rhs.a + this.c * rhs.b;
        double bb = this.b * rhs.a + this.d * rhs.b;
        double cc = this.a * rhs.c + this.c * rhs.d;
        double dd = this.b * rhs.c + this.d * rhs.d;
        double ee = this.a * rhs.e + this.c * rhs.f + this.e;
        double ff = this.b * rhs.e + this.d * rhs.f + this.f;
        return new AffineMatrix(aa, bb, cc, dd, ee, ff);
    }

    /**
     * 从左到右依次相乘所有矩阵，忽略其中的 {@code null} 矩阵（为了使用方便）。
     *
     * @param matrices 矩阵列表
     * @return 乘积
     */
    public static AffineMatrix multiplyAll(AffineMatrix... matrices) {
        AffineMatrix result = null;
        for (AffineMatrix matrix : matrices) {
            if (result == null) {
                result = matrix;
            } else {
                result = result.multiply(matrix);
            }
        }
        return result;
    }

    /**
     * 求矩阵的逆矩阵。
     *
     * @return 逆矩阵（若矩阵不可逆则返回 {@code null}）。
     */
    public AffineMatrix invert() {
        // 3x3 矩阵 M 可以分解为 M = M1 * M2：
        //         M1          M2
        //      / 1 0 e \   / a c 0 \
        //      | 0 1 f | * | b d 0 |
        //      \ 0 0 1 /   \ 0 0 1 /
        //
        // 可逆 2x2 矩阵的逆矩阵由以下公式给出：
        //
        //      / A B \⁻¹     1   /  D -B \
        //      \ C D /   = ----- \ -C  A /
        //                  AD-BC
        //
        // 令 B=c、C=b（以便用相同的字母套用通用公式）。
        //
        //     M⁻¹ = (M1 * M2)⁻¹ = M2⁻¹ * M1⁻¹
        //
        //                  M2⁻¹              M1⁻¹
        //           /----------------\
        //             1   /  d -B  0 \   / 1  0 -e \
        //         = ----- | -C  a  0 | * | 0  1 -f |
        //           ad-BC \  0  0  1 /   \ 0  0  1 /
        //
        // 换回原来的字母：
        //
        //             1   /  d -c  0 \   / 1  0 -e \
        //     M⁻¹ = ----- | -b  a  0 | * | 0  1 -f |
        //           ad-cb \  0  0  1 /   \ 0  0  1 /
        //
        //             1   /  d -c  cf-de \
        //         = ----- | -b  a  be-af |
        //           ad-cb \  0  0    1   /

        double det = a * d - c * b;
        if (det == 0) {
            // 不可逆
            return null;
        }

        double aa = d / det;
        double bb = -b / det;
        double cc = -c / det;
        double dd = a / det;
        double ee = (c * f - d * e) / det;
        double ff = (b * e - a * f) / det;

        return new AffineMatrix(aa, bb, cc, dd, ee, ff);
    }

    /**
     * 返回以中心点（0.5, 0.5）为基准应用该变换后的矩阵。
     *
     * @return 结果矩阵
     */
    public AffineMatrix fromCenter() {
        return translate(0.5, 0.5).multiply(this).multiply(translate(-0.5, -0.5));
    }

    /**
     * 返回应用了指定宽高比的该变换。
     *
     * @param ar 宽高比
     * @return 结果矩阵
     */
    public AffineMatrix withAspectRatio(double ar) {
        return scale(1 / ar, 1).multiply(this).multiply(scale(ar, 1));
    }

    /**
     * 返回应用了指定宽高比的该变换。
     *
     * @param size 用于描述宽高比的尺寸
     * @return 变换矩阵
     */
    public AffineMatrix withAspectRatio(Size size) {
        double ar = (double) size.getWidth() / size.getHeight();
        return withAspectRatio(ar);
    }

    /**
     * 返回一个平移矩阵。
     *
     * @param x 水平方向平移量
     * @param y 垂直方向平移量
     * @return 矩阵
     */
    public static AffineMatrix translate(double x, double y) {
        return new AffineMatrix(1, 0, 0, 1, x, y);
    }

    /**
     * 返回一个缩放矩阵。
     *
     * @param x 水平方向缩放比例
     * @param y 垂直方向缩放比例
     * @return 矩阵
     */
    public static AffineMatrix scale(double x, double y) {
        return new AffineMatrix(x, 0, 0, y, 0, 0);
    }

    /**
     * 返回一个缩放矩阵。
     *
     * @param from 源尺寸
     * @param to   目标尺寸
     * @return 矩阵
     */
    public static AffineMatrix scale(Size from, Size to) {
        double scaleX = (double) to.getWidth() / from.getWidth();
        double scaleY = (double) to.getHeight() / from.getHeight();
        return scale(scaleX, scaleY);
    }

    /**
     * 返回一个执行“重新取景”（裁剪矩形区域）的矩阵。
     * <p/>
     * <code>(x, y)</code> 为左下角坐标，<code>(w, h)</code> 为矩形的尺寸。
     *
     * @param x 水平坐标（向右递增）
     * @param y 垂直坐标（向上递增）
     * @param w 宽度
     * @param h 高度
     * @return 矩阵
     */
    public static AffineMatrix reframe(double x, double y, double w, double h) {
        if (w == 0 || h == 0) {
            throw new IllegalArgumentException("Cannot reframe to an empty area: " + w + "x" + h);
        }
        return scale(1 / w, 1 / h).multiply(translate(-x, -y));
    }

    /**
     * 返回一个正交旋转矩阵。
     *
     * @param ccwRotation 逆时针旋转次数
     * @return 矩阵
     */
    public static AffineMatrix rotateOrtho(int ccwRotation) {
        switch (ccwRotation) {
            case 0:
                return IDENTITY;
            case 1:
                // 逆时针 90°
                return new AffineMatrix(0, 1, -1, 0, 1, 0);
            case 2:
                // 180°
                return new AffineMatrix(-1, 0, 0, -1, 1, 1);
            case 3:
                // 顺时针 90°
                return new AffineMatrix(0, -1, 1, 0, 0, 1);
            default:
                throw new IllegalArgumentException("Invalid rotation: " + ccwRotation);
        }
    }

    /**
     * 返回一个水平翻转矩阵。
     *
     * @return 矩阵
     */
    public static AffineMatrix hflip() {
        return new AffineMatrix(-1, 0, 0, 1, 1, 0);
    }

    /**
     * 返回一个垂直翻转矩阵。
     *
     * @return 矩阵
     */
    public static AffineMatrix vflip() {
        return new AffineMatrix(1, 0, 0, -1, 0, 1);
    }

    /**
     * 返回一个旋转矩阵。
     *
     * @param ccwDegrees 角度（单位：度，逆时针为正）
     * @return 矩阵
     */
    public static AffineMatrix rotate(double ccwDegrees) {
        double radians = Math.toRadians(ccwDegrees);
        double cos = Math.cos(radians);
        double sin = Math.sin(radians);
        return new AffineMatrix(cos, sin, -sin, cos, 0, 0);
    }

    /**
     * 将该仿射变换导出为 4x4 列主序矩阵。
     *
     * @param matrix 输出的 4x4 矩阵
     */
    public void to4x4(float[] matrix) {
        // matrix 是列主序的 4x4 矩阵

        // 第 0 列
        matrix[0] = (float) a;
        matrix[1] = (float) b;
        matrix[2] = 0;
        matrix[3] = 0;

        // 第 1 列
        matrix[4] = (float) c;
        matrix[5] = (float) d;
        matrix[6] = 0;
        matrix[7] = 0;

        // 第 2 列
        matrix[8] = 0;
        matrix[9] = 0;
        matrix[10] = 1;
        matrix[11] = 0;

        // 第 3 列
        matrix[12] = (float) e;
        matrix[13] = (float) f;
        matrix[14] = 0;
        matrix[15] = 1;
    }

    /**
     * 将该仿射变换导出为 4x4 列主序矩阵。
     *
     * @return 4x4 矩阵
     */
    public float[] to4x4() {
        float[] matrix = new float[16];
        to4x4(matrix);
        return matrix;
    }
}
