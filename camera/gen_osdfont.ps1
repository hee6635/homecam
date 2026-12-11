param([string]$Out = "$PSScriptRoot\osdfont.bin", [string]$Preview = "")
# Renders the glyphs the camera time stamp needs (digits, punctuation, weekdays, 오전/오후 and a
# video camera icon) into an alpha atlas for osdhook.so. One set per stream size.
#
# File layout (little endian):
#   "OSDF" u8 version=1 u8 nsets
#   per set: u16 height, u16 nglyphs, then per glyph: u32 codepoint, u16 width, then width*height alpha bytes
Add-Type -AssemblyName System.Drawing
if (-not ("OsdFontGen" -as [type])) {
Add-Type -ReferencedAssemblies System.Drawing -TypeDefinition @'
using System; using System.Drawing; using System.Drawing.Drawing2D; using System.Drawing.Text; using System.IO; using System.Collections.Generic;
public static class OsdFontGen {
  public static string Chars = "0123456789.():일월화수목금토오전후";
  static byte[,] Render(string s, Font f, int h, float yoff, out int x0, out int x1) {
    int W = (int)(f.Size * 3) + 8;
    using (var b = new Bitmap(W, h)) using (var g = Graphics.FromImage(b)) {
      g.Clear(Color.Black); g.TextRenderingHint = TextRenderingHint.AntiAlias;
      g.DrawString(s, f, Brushes.White, 4, yoff, StringFormat.GenericTypographic);
      var a = new byte[h, W]; x0 = W; x1 = -1;
      for (int y = 0; y < h; y++) for (int x = 0; x < W; x++) { byte v = b.GetPixel(x, y).R; a[y, x] = v; if (v > 8) { if (x < x0) x0 = x; if (x > x1) x1 = x; } }
      return a;
    }
  }
  static float CenterOffset(Font f, int h) {
    // put the ink of a sample string in the vertical middle of the cell
    using (var b = new Bitmap((int)(f.Size * 12), h * 2)) using (var g = Graphics.FromImage(b)) {
      g.Clear(Color.Black); g.TextRenderingHint = TextRenderingHint.AntiAlias;
      g.DrawString("2026(금)오후", f, Brushes.White, 0, h / 2f, StringFormat.GenericTypographic);
      int top = -1, bot = -1;
      for (int y = 0; y < b.Height; y++) for (int x = 0; x < b.Width; x++) if (b.GetPixel(x, y).R > 60) { if (top < 0) top = y; bot = y; }
      float mid = (top + bot) / 2f - h / 2f;   // ink middle relative to drawing origin
      return h / 2f - mid;
    }
  }
  public static void Write(BinaryWriter w, float px, int h, float iconStroke) {
    using (var f = new Font("Malgun Gothic", px, FontStyle.Bold, GraphicsUnit.Pixel)) {
      float yoff = CenterOffset(f, h);
      var glyphs = new List<KeyValuePair<int, byte[,]>>();
      int digitW = 0;
      foreach (char c in "0123456789") { int a0, a1; Render(c.ToString(), f, h, yoff, out a0, out a1); digitW = Math.Max(digitW, a1 - a0 + 1); }
      foreach (char c in Chars) {
        int x0, x1; var a = Render(c.ToString(), f, h, yoff, out x0, out x1);
        int inkW = x1 - x0 + 1, cw = inkW, pad = 0;
        if (char.IsDigit(c)) { cw = digitW; pad = (digitW - inkW) / 2; }      // tabular digits
        var g = new byte[h, cw];
        for (int y = 0; y < h; y++) for (int x = 0; x < inkW; x++) g[y, x + pad] = a[y, x0 + x];
        glyphs.Add(new KeyValuePair<int, byte[,]>(c, g));
      }
      glyphs.Add(new KeyValuePair<int, byte[,]>(0xE000, Icon(h, px, iconStroke)));
      w.Write((ushort)h); w.Write((ushort)glyphs.Count);
      foreach (var kv in glyphs) {
        int gw = kv.Value.GetLength(1);
        w.Write((uint)kv.Key); w.Write((ushort)gw);
        for (int y = 0; y < h; y++) for (int x = 0; x < gw; x++) w.Write(kv.Value[y, x]);
      }
    }
  }
  static byte[,] Icon(int h, float px, float stroke) {
    // video camera outline: rounded body + lens triangle, about the size of a capital letter
    float bh = px * 0.62f, bw = px * 0.72f, tw = px * 0.34f;
    int W = (int)Math.Ceiling(bw + tw + stroke * 2) + 2;
    using (var b = new Bitmap(W, h)) using (var g = Graphics.FromImage(b)) {
      g.Clear(Color.Black); g.SmoothingMode = SmoothingMode.AntiAlias;
      float top = (h - bh) / 2f, left = stroke / 2f + 0.5f, r = px * 0.12f;
      using (var pen = new Pen(Color.White, stroke)) using (var path = new GraphicsPath()) {
        path.AddArc(left, top, r * 2, r * 2, 180, 90); path.AddArc(left + bw - r * 2, top, r * 2, r * 2, 270, 90);
        path.AddArc(left + bw - r * 2, top + bh - r * 2, r * 2, r * 2, 0, 90); path.AddArc(left, top + bh - r * 2, r * 2, r * 2, 90, 90);
        path.CloseFigure(); g.DrawPath(pen, path);
        float lx = left + bw + stroke * 0.6f, cy = top + bh / 2f;
        g.FillPolygon(Brushes.White, new[] { new PointF(lx, cy - bh * 0.12f), new PointF(lx + tw, cy - bh * 0.42f),
                                              new PointF(lx + tw, cy + bh * 0.42f), new PointF(lx, cy + bh * 0.12f) });
      }
      var a = new byte[h, W];
      for (int y = 0; y < h; y++) for (int x = 0; x < W; x++) a[y, x] = b.GetPixel(x, y).R;
      return a;
    }
  }
}
'@
}
$ms = New-Object IO.MemoryStream; $w = New-Object IO.BinaryWriter $ms
$w.Write([Text.Encoding]::ASCII.GetBytes("OSDF")); $w.Write([byte]1); $w.Write([byte]2)
[OsdFontGen]::Write($w, 25, 30, 2.4)   # mainstream (1920x1080): text cell 30 px, inside a 44 px pill
[OsdFontGen]::Write($w, 12, 14, 1.3)   # substream (640x360)
$w.Flush(); [IO.File]::WriteAllBytes($Out, $ms.ToArray())
"wrote $Out ($($ms.Length) bytes)"
