"""Isometric kind artwork, in the package icon's projection and palette.

The package icon is a box drawn with three faces and three shades, so every kind
glyph is built the same way: the same projection, the same amber faces, and a
silhouette that says what the kind is - a cube inside a cube for a class, a two-pin
plug for an interface, a triangle of cubes for an enum.

One footprint for every glyph: the primary cube fills the same 52 by 55 box the
package icon fills (x 6..58, y 6..61 of the 64-unit canvas). The marks are painted
at two sizes - 22px in the title bar and 16px in the sidebar - and a glyph drawn
smaller than its neighbours reads as a different shape there, not as a smaller
one. The cube's height follows from the projection: with the ground edges at the
2 to 1 dimetric the package box uses, a cube's vertical edge is the screen length
of its ground edge, sqrt(sx^2 + (sx/2)^2). Anything shorter is a squashed cube.

Painted, not masked: the title bar shows the artwork as drawn, the way the package
box has always shown there.
"""
import math
import os

OUT = os.path.join(os.path.dirname(os.path.dirname(os.path.dirname(
        os.path.abspath(__file__)))), "tools", "javadoc", "assets", "img")

# package.svg's own face colours
TOP = "#ffd488"
LEFT = "#ffb739"
RIGHT = "#fb992d"
EDGE = "#f67a21"
DARK = "#e06a15"


def poly(points, fill, opacity=None, stroke=None, width=None):
    d = "M" + " ".join("%g %g" % p for p in points) + "z"
    op = " fill-opacity='%s'" % opacity if opacity else ""
    if stroke:
        return ("<path d='%s' fill='%s'%s stroke='%s' stroke-width='%s' "
                "stroke-linejoin='round'/>" % (d, fill, op, stroke, width))
    return "<path d='%s' fill='%s'%s/>" % (d, fill, op)


def height(sx):
    """The vertical edge that makes a cube of ground half-width sx a cube.

    The ground edge runs sx across and sx/2 up, so its screen length is this; the
    third axis of an isometric solid projects at the same length.
    """
    return round(math.hypot(sx, sx / 2), 2)


def cube(x, y, sx, h=None, sy=None):
    """An isometric cube: front-bottom corner at (x, y), ground half-widths sx and
    sy (the two ground edges run up-right and up-left), height h.

    sy defaults to sx and h to height(sx), which is what keeps the solid a cube
    rather than a slab standing on a diamond.

    @returns the three visible faces in paint order, and the eight corners
    """
    sy = sx if sy is None else sy
    h = height(sx) if h is None else h
    c = dict(f=(x, y), r=(x + sx, y - sy * 0.5), b=(x, y - sy), l=(x - sx, y - sy * 0.5),
             ft=(x, y - h), rt=(x + sx, y - sy * 0.5 - h), bt=(x, y - sy - h),
             lt=(x - sx, y - sy * 0.5 - h))
    faces = (poly([c["l"], c["f"], c["ft"], c["lt"]], LEFT)
             + poly([c["f"], c["r"], c["rt"], c["ft"]], RIGHT)
             + poly([c["lt"], c["ft"], c["rt"], c["bt"]], TOP))
    return faces, c


def svg(body):
    return ("<svg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 64 64'>"
            + body + "</svg>")


# The box the package icon fills, and the cube that fills it: 52 across, 55 tall.
SX = 26
H = height(SX)

# object: the plain cube - every type is one
body, v = cube(32, 61, SX)
object_glyph = svg(body)

# class: a cube holding a cube - the type and the members it carries
glass = (poly([v["l"], v["f"], v["ft"], v["lt"]], LEFT, ".26")
         + poly([v["f"], v["r"], v["rt"], v["ft"]], RIGHT, ".26")
         + poly([v["lt"], v["ft"], v["rt"], v["bt"]], TOP, ".26")
         + poly([v["l"], v["f"], v["r"], v["rt"], v["bt"], v["lt"]], "none",
                None, LEFT, 1.6)
         + "<path d='M%g %g %g %g %g %gM%g %g %g %gM%g %g %g %g %g %g' fill='none' "
           "stroke='%s' stroke-width='1.2' stroke-opacity='.75'/>"
           % (v["l"] + v["b"] + v["r"] + v["b"] + v["bt"] + v["lt"] + v["ft"]
              + v["rt"] + (LEFT,)))
# The member cube, set at the centre of the outer one rather than on its floor.
inner, _ = cube(32, 45, 11)
class_glyph = svg(glass + inner)

# interface: a plug - the surface other types connect to. The body is the same
# footprint as the package box; the two prongs stand on its top face and carry the
# silhouette up to the top of the canvas, so the mark is as tall as its neighbours
# rather than a slab lying under them.
body_h = 10
plug_body, p = cube(32, 61, SX, body_h)
PRONG = 6                        # a prong's ground half-width
prong_x, prong_y = 20, 38        # both bases sit on the body's top face
prong_h = prong_y - PRONG - 6    # and their backs reach the canvas top, y 6
prongs = (cube(prong_x, prong_y, PRONG, prong_h)[0]
          + cube(64 - prong_x, prong_y, PRONG, prong_h)[0])
interface_glyph = svg(plug_body + prongs)

# enum: three cubes at the corners of a triangle - the fixed set of instances. The
# far cube sits above and between the two near ones and is painted first, so the
# near pair overlaps it the way the projection asks. Three in a row leaves the top of
# the canvas empty; the triangle fills it at the size the single cubes use.
ES = 12
enum_body = cube(32, 32.3, ES)[0] + cube(16, 60, ES)[0] + cube(48, 60, ES)[0]
enum_glyph = svg(enum_body)

# annotation: a cube with a mark set on its top face
top_y = (v["lt"][1] + v["ft"][1] + v["rt"][1] + v["bt"][1]) / 4
mark = poly([(32, top_y - 5.5), (43, top_y), (32, top_y + 5.5), (21, top_y)], EDGE)
annotation_glyph = svg(body + mark)

# record: a cube with a band across both visible faces - a labelled carrier
band = 8
band_left = poly([v["l"], v["f"], (v["f"][0], v["f"][1] - band),
                  (v["l"][0], v["l"][1] - band)], EDGE)
band_right = poly([(v["f"][0], v["f"][1]), v["r"], (v["r"][0], v["r"][1] - band),
                   (v["f"][0], v["f"][1] - band)], DARK)
record_glyph = svg(body + band_left + band_right)

for name, art in (("class", class_glyph), ("interface", interface_glyph),
                  ("enum", enum_glyph), ("annotation", annotation_glyph),
                  ("record", record_glyph), ("object", object_glyph)):
    open(os.path.join(OUT, "art-%s.svg" % name), "w", encoding="utf-8").write(art + "\n")
    print("art-%s.svg" % name, len(art))
