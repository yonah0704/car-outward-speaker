package com.car.talk;

/**
 * 最小 QR 码生成器（字节模式、纠错等级 L、版本 1~4）。
 *
 * 为什么自己写：车机上没有网络、没有 ZIP 依赖，也不引第三方 jar（构建脚本是纯 javac）。
 * 需求又极小 —— 只需把一个像 `http://192.168.43.1:8088` 这样的短地址编成二维码，
 * 长度不超过 78 字节。所以只实现 L 级的 V1~V4，恰好**每个版本都是单块交织**，
 * 省掉多块交错那段最容易写错的分支。
 *
 * 参考 ISO/IEC 18004 的公开结构：功能图形（寻像/定时/校正/暗模块）、
 * 8 种掩码按惩罚分择优、格式信息用 BCH(15,5)。
 */
public final class QrCode {
    /** 纠错等级 L 的单块参数：{数据码字数, 纠错码字数} */
    private static final int[][] EC_L = {
            {19, 7},    // V1
            {34, 10},   // V2
            {55, 15},   // V3
            {80, 20},   // V4
    };

    private final int version;
    private final int size;
    private final boolean[][] dark;      // true = 黑
    private final boolean[][] func;      // true = 功能图形（不参与数据/掩码）

    private QrCode(int version) {
        this.version = version;
        this.size = 17 + 4 * version;
        this.dark = new boolean[size][size];
        this.func = new boolean[size][size];
    }

    /**
     * 生成二维码矩阵。
     * @return size×size 的布尔矩阵，true 表示黑点
     */
    public static boolean[][] encode(String text) {
        byte[] data = text.getBytes();
        int ver = 1;
        for (int v = 1; v <= 4; v++) {
            /* 字节模式开销：4 bit 模式 + 8 bit 长度 = 12 bit，即 1.5 字节，
               再留一格给终止符，容量取整后减 2 是安全值 */
            if (data.length <= EC_L[v - 1][0] - 2) { ver = v; break; }
            ver = 4;
        }
        QrCode q = new QrCode(ver);
        q.drawFunctionPatterns();
        int[] codewords = q.makeCodewords(data);
        q.placeData(codewords);
        int bestMask = q.chooseMask();
        q.applyMask(bestMask);
        q.drawFormat(bestMask);
        return q.dark;
    }

    // ---------------- 码字 ----------------

    private int[] makeCodewords(byte[] data) {
        int dataLen = EC_L[version - 1][0];
        int eccLen = EC_L[version - 1][1];
        int[] bits = new int[dataLen * 8];
        int p = 0;
        p = put(bits, p, 0b0100, 4);              // 字节模式
        p = put(bits, p, data.length, 8);         // V1~V9 长度 8 bit
        for (byte b : data) p = put(bits, p, b & 0xFF, 8);
        /* 终止符最多 4 bit，然后补 0 到字节边界 */
        int term = Math.min(4, bits.length - p);
        p = put(bits, p, 0, term);
        while (p % 8 != 0 && p < bits.length) bits[p++] = 0;

        int[] cw = new int[dataLen];
        for (int i = 0; i < dataLen; i++) {
            int v = 0;
            for (int k = 0; k < 8; k++) v = (v << 1) | (i * 8 + k < bits.length ? bits[i * 8 + k] : 0);
            cw[i] = v;
        }
        /* 填充字节固定从 0xEC 开始交替（规范原文就是这个顺序），不能按「下标奇偶」决定：
           数据比特凑到奇数个码字时，两种算法给出的首字节正好相反，
           解出来就是一条尾部乱码的地址。34 字节的地址恰好凑成偶数，所以之前没暴露。 */
        for (int i = (p + 7) / 8, k = 0; i < dataLen; i++, k++) cw[i] = ((k & 1) == 0) ? 0xEC : 0x11;

        int[] ecc = rs(cw, eccLen);
        int[] out = new int[dataLen + eccLen];
        System.arraycopy(cw, 0, out, 0, dataLen);
        System.arraycopy(ecc, 0, out, dataLen, eccLen);
        return out;
    }

    private static int put(int[] bits, int p, int v, int n) {
        for (int i = n - 1; i >= 0; i--) {
            if (p < bits.length) bits[p++] = (v >>> i) & 1;
            else p++;
        }
        return p;
    }

    // ---------------- Reed-Solomon (GF(256), 0x11D) ----------------

    private static final int[] EXP = new int[512];
    private static final int[] LOG = new int[256];

    static {
        int x = 1;
        for (int i = 0; i < 255; i++) {
            EXP[i] = x;
            LOG[x] = i;
            x <<= 1;
            if ((x & 0x100) != 0) x ^= 0x11D;
        }
        for (int i = 255; i < 512; i++) EXP[i] = EXP[i - 255];
    }

    private static int mul(int a, int b) {
        if (a == 0 || b == 0) return 0;
        return EXP[LOG[a] + LOG[b]];
    }

    /** 返回 n 个纠错码字 */
    private static int[] rs(int[] data, int n) {
        /* 生成多项式 ∏(x - α^i)，i=0..n-1 */
        int[] gen = new int[n];
        gen[n - 1] = 1;
        int root = 1;
        for (int i = 0; i < n; i++) {
            for (int j = 0; j < n; j++) {
                gen[j] = mul(gen[j], root);
                if (j + 1 < n) gen[j] ^= gen[j + 1];
            }
            root = mul(root, 2);
        }
        int[] rem = new int[n];
        for (int d : data) {
            int factor = d ^ rem[0];
            System.arraycopy(rem, 1, rem, 0, n - 1);
            rem[n - 1] = 0;
            for (int i = 0; i < n; i++) rem[i] ^= mul(gen[i], factor);
        }
        return rem;
    }

    // ---------------- 功能图形 ----------------

    private void drawFunctionPatterns() {
        for (int i = 0; i < size; i++) {
            setFunc(6, i, i % 2 == 0);       // 横向定时
            setFunc(i, 6, i % 2 == 0);       // 纵向定时
        }
        finder(0, 0);
        finder(size - 7, 0);
        finder(0, size - 7);
        /* 校正图形：V2~V4 只有一个，位置 (size-7, size-7) */
        if (version >= 2) alignment(size - 7, size - 7);
        /* 预占格式信息区（值稍后填）。第 6 行/列是定时图形，不能被抹掉，
           否则 (8,6) 与 (6,8) 两个模块会从黑变白，解码器看到的定时线断一格。 */
        for (int i = 0; i < 9; i++) {
            if (i == 6) continue;
            setFunc(8, i, false);
            setFunc(i, 8, false);
        }
        for (int i = 0; i < 8; i++) {
            setFunc(8, size - 1 - i, false);
            setFunc(size - 1 - i, 8, false);
        }
        setFunc(size - 8, 8, true);          // 暗模块
    }

    private void finder(int row, int col) {
        for (int r = -1; r <= 7; r++) {
            for (int c = -1; c <= 7; c++) {
                int rr = row + r, cc = col + c;
                if (rr < 0 || cc < 0 || rr >= size || cc >= size) continue;
                boolean on;
                if (r < 0 || r > 6 || c < 0 || c > 6) on = false;              // 分隔带
                else on = (r == 0 || r == 6 || c == 0 || c == 6)               // 外框
                        || (r >= 2 && r <= 4 && c >= 2 && c <= 4);             // 内核
                setFunc(rr, cc, on);
            }
        }
    }

    private void alignment(int row, int col) {
        for (int r = -2; r <= 2; r++) {
            for (int c = -2; c <= 2; c++) {
                boolean on = (Math.max(Math.abs(r), Math.abs(c)) != 1);
                setFunc(row + r, col + c, on);
            }
        }
    }

    private void setFunc(int row, int col, boolean on) {
        if (row < 0 || col < 0 || row >= size || col >= size) return;
        dark[row][col] = on;
        func[row][col] = true;
    }

    // ---------------- 数据放置 ----------------

    private void placeData(int[] cw) {
        int total = 0;
        for (int v : cw) total += 8;
        int idx = 0;
        boolean up = true;
        for (int right = size - 1; right >= 1; right -= 2) {
            if (right == 6) right = 5;                 // 跳过定时列
            for (int k = 0; k < size; k++) {
                int row = up ? size - 1 - k : k;
                for (int c = 0; c < 2; c++) {
                    int col = right - c;
                    if (func[row][col]) continue;
                    boolean bit = false;
                    if (idx < total) {
                        bit = ((cw[idx >>> 3] >>> (7 - (idx & 7))) & 1) != 0;
                    }
                    dark[row][col] = bit;
                    idx++;
                }
            }
            up = !up;
        }
    }

    // ---------------- 掩码 ----------------

    private static boolean maskBit(int mask, int r, int c) {
        switch (mask) {
            case 0: return (r + c) % 2 == 0;
            case 1: return r % 2 == 0;
            case 2: return c % 3 == 0;
            case 3: return (r + c) % 3 == 0;
            case 4: return (r / 2 + c / 3) % 2 == 0;
            case 5: return (r * c) % 2 + (r * c) % 3 == 0;
            case 6: return ((r * c) % 2 + (r * c) % 3) % 2 == 0;
            default: return ((r + c) % 2 + (r * c) % 3) % 2 == 0;
        }
    }

    private void applyMask(int mask) {
        for (int r = 0; r < size; r++) {
            for (int c = 0; c < size; c++) {
                if (!func[r][c] && maskBit(mask, r, c)) dark[r][c] = !dark[r][c];
            }
        }
    }

    /**
     * 挑掩码：只算「同色连续段」和「2×2 同色块」两项惩罚。
     * 完整规范还有「1:1:3:1:1 图形」一项，但那一项主要是为了避开与寻像图形相似的图案，
     * 我们的内容短、随机性够，省掉它不影响可扫性。
     */
    private int chooseMask() {
        int best = 0, bestScore = Integer.MAX_VALUE;
        boolean[][] raw = new boolean[size][size];
        for (int r = 0; r < size; r++) System.arraycopy(dark[r], 0, raw[r], 0, size);

        for (int m = 0; m < 8; m++) {
            for (int r = 0; r < size; r++) {
                for (int c = 0; c < size; c++) {
                    dark[r][c] = raw[r][c];
                    if (!func[r][c] && maskBit(m, r, c)) dark[r][c] = !dark[r][c];
                }
            }
            drawFormat(m);
            int score = penalty();
            if (score < bestScore) { bestScore = score; best = m; }
        }
        for (int r = 0; r < size; r++) System.arraycopy(raw[r], 0, dark[r], 0, size);
        return best;
    }

    private int penalty() {
        int score = 0;
        for (int r = 0; r < size; r++) {
            int run = 1;
            for (int c = 1; c < size; c++) {
                if (dark[r][c] == dark[r][c - 1]) run++;
                else { if (run >= 5) score += run - 2; run = 1; }
            }
            if (run >= 5) score += run - 2;
        }
        for (int c = 0; c < size; c++) {
            int run = 1;
            for (int r = 1; r < size; r++) {
                if (dark[r][c] == dark[r - 1][c]) run++;
                else { if (run >= 5) score += run - 2; run = 1; }
            }
            if (run >= 5) score += run - 2;
        }
        for (int r = 0; r + 1 < size; r++) {
            for (int c = 0; c + 1 < size; c++) {
                boolean v = dark[r][c];
                if (v == dark[r][c + 1] && v == dark[r + 1][c] && v == dark[r + 1][c + 1]) score += 3;
            }
        }
        return score;
    }

    // ---------------- 格式信息 ----------------

    /**
     * 两份格式信息。
     *
     * 注意 setFunc 的参数是 (row, col)，而公开资料里的写法普遍是 (x, y) —— 也就是
     * (col, row)。第一版照抄 (x, y) 的结果就是两份格式信息被整体转置：竖向那串跑到
     * 横向、横向那串跑到竖向。因为两份内容相同，肉眼看二维码还挺正常，但解码器
     * 读不到纠错等级和掩码，直接判定「这不是二维码」（实测 CoreImage 报 NO_QR_FOUND）。
     */
    private void drawFormat(int mask) {
        int data = (0b01 << 3) | mask;          // 纠错等级 L = 01
        int rem = data;
        for (int i = 0; i < 10; i++) {
            rem = (rem << 1) ^ ((rem >>> 9) * 0x537);
        }
        int bits = ((data << 10) | (rem & 0x3FF)) ^ 0x5412;

        /* 第一份：左上角，竖着排 0~5 位，绕开第 6 行的定时图形 */
        for (int i = 0; i <= 5; i++) setFunc(i, 8, bit(bits, i));
        setFunc(7, 8, bit(bits, 6));
        setFunc(8, 8, bit(bits, 7));
        setFunc(8, 7, bit(bits, 8));
        for (int i = 9; i <= 14; i++) setFunc(8, 14 - i, bit(bits, i));

        /* 第二份：横向在左下，竖向在右上 */
        for (int i = 0; i <= 7; i++) setFunc(8, size - 1 - i, bit(bits, i));
        for (int i = 8; i <= 14; i++) setFunc(size - 15 + i, 8, bit(bits, i));

        setFunc(size - 8, 8, true);              // 暗模块（可能被上面覆盖）
    }

    private static boolean bit(int v, int i) { return ((v >>> i) & 1) != 0; }
}
