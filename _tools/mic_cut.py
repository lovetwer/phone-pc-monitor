from PIL import Image, ImageDraw

src = r"d:\Project\oldphone-moniter\_tools\mic_3d_raw.jpg"
dst = r"d:\Project\oldphone-moniter\app-native\res\drawable-nodpi\mic_3d.png"

im = Image.open(src).convert("RGBA")
w, h = im.size

# 只清与边缘连通的白底（洪泛填充），球头的白色高光在内部，不受影响
MARK = (255, 0, 255, 255)
seeds = [(0, 0), (w - 1, 0), (0, h - 1), (w - 1, h - 1),
         (w // 2, 0), (w // 2, h - 1), (0, h // 2), (w - 1, h // 2)]
for s in seeds:
    ImageDraw.floodfill(im, s, MARK, thresh=36)

px = list(im.getdata())
out = [(0, 0, 0, 0) if p[:3] == (255, 0, 255) else (p[0], p[1], p[2], 255) for p in px]
im.putdata(out)

bbox = im.getbbox()
im = im.crop(bbox)
side = max(im.size)
sq = Image.new("RGBA", (side, side), (0, 0, 0, 0))
sq.paste(im, ((side - im.size[0]) // 2, (side - im.size[1]) // 2))
sq = sq.resize((512, 512), Image.LANCZOS)
sq.save(dst)
print("saved", dst, "content bbox", bbox, "size", sq.size)
