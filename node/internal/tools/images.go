package tools

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"fmt"
	"image"
	"image/jpeg"
	"image/png"
	"path"
	"path/filepath"
	"strings"

	_ "image/gif"

	"golang.org/x/image/draw"
	_ "golang.org/x/image/webp"

	"collab/node/internal/provider"
)

const (
	maxImageReadBytes   = 5 << 20
	maxImageEncoded     = 1<<20 + 512<<10 // 1.5 MiB
	maxImageDimension   = 1568
	maxImagePixels      = 40_000_000
	imageReadNotePrefix = "image note: "
)

type preparedImage struct {
	Data     []byte
	MimeType string
	Width    int
	Height   int
}

func isImagePath(name string) bool {
	switch strings.ToLower(path.Ext(name)) {
	case ".png", ".jpg", ".jpeg", ".webp", ".gif":
		return true
	default:
		return false
	}
}

func (r *Registry) imageNote(name string, size int64, note string) Outcome {
	return success(map[string]any{
		"path": filepath.ToSlash(name),
		"kind": "image",
		"note": imageReadNotePrefix + note,
	}, Outcome{})
}

func (r *Registry) readImageOutcome(ctx context.Context, name string, size int64) Outcome {
	if !r.options.Vision {
		return r.imageNote(name, size, fmt.Sprintf("image file (%d bytes) is not shown because the active model does not support vision", size))
	}
	if size < 0 {
		size = 0
	}
	if size > maxImageReadBytes {
		return r.imageNote(name, size, fmt.Sprintf("image file (%d bytes) exceeds the %d byte limit and is not shown", size, maxImageReadBytes))
	}
	data, err := r.readFileLimited(ctx, name, maxImageReadBytes)
	if err != nil {
		return r.imageNote(name, size, "image could not be read: "+boundedErr(err))
	}
	prepared, err := prepareImage(data)
	if err != nil {
		return r.imageNote(name, size, "image could not be decoded: "+boundedErr(err))
	}
	sum := sha256.Sum256(data)
	digest := hex.EncodeToString(sum[:])
	return success(map[string]any{
		"path": filepath.ToSlash(name),
		"kind": "image",
		"image": map[string]any{
			"type":     "image_ref",
			"path":     filepath.ToSlash(name),
			"sha256":   digest,
			"mimeType": prepared.MimeType,
			"width":    prepared.Width,
			"height":   prepared.Height,
			"bytes":    len(prepared.Data),
		},
	}, Outcome{})
}

func boundedErr(err error) string {
	if err == nil {
		return ""
	}
	msg := err.Error()
	if len(msg) > 200 {
		msg = msg[:200] + "…"
	}
	return msg
}

// ResolveImageRef re-reads a persisted image reference from the frozen project
// root, verifies its SHA-256, and returns a bounded base64 image part for the
// provider request. Missing or changed files return a bounded error.
func (r *Registry) ResolveImageRef(name, wantSHA string) (provider.ImagePart, error) {
	clean, err := cleanRelative(name, false)
	if err != nil {
		return provider.ImagePart{}, err
	}
	if !isImagePath(clean) {
		return provider.ImagePart{}, errors.New("not an image file")
	}
	data, err := r.readFileLimited(context.Background(), clean, maxImageReadBytes)
	if err != nil {
		return provider.ImagePart{}, err
	}
	sum := sha256.Sum256(data)
	digest := hex.EncodeToString(sum[:])
	if wantSHA == "" || !strings.EqualFold(digest, wantSHA) {
		return provider.ImagePart{}, errors.New("image file changed since it was read")
	}
	prepared, err := prepareImage(data)
	if err != nil {
		return provider.ImagePart{}, err
	}
	return provider.ImagePart{
		Type:     "image",
		MimeType: prepared.MimeType,
		Data:     base64.StdEncoding.EncodeToString(prepared.Data),
		Path:     filepath.ToSlash(clean),
		SHA256:   digest,
	}, nil
}

func prepareImage(data []byte) (preparedImage, error) {
	cfg, format, err := image.DecodeConfig(bytes.NewReader(data))
	if err != nil {
		return preparedImage{}, errors.New("unsupported or corrupt image")
	}
	if cfg.Width <= 0 || cfg.Height <= 0 || int64(cfg.Width)*int64(cfg.Height) > maxImagePixels {
		return preparedImage{}, errors.New("image dimensions are out of bounds")
	}
	img, _, err := image.Decode(bytes.NewReader(data))
	if err != nil {
		return preparedImage{}, errors.New("unsupported or corrupt image")
	}
	base := downscaleImage(img, maxImageDimension, maxImageDimension)
	w, h := base.Bounds().Dx(), base.Bounds().Dy()
	if w <= 0 || h <= 0 {
		return preparedImage{}, errors.New("image has no pixels")
	}
	preferPNG := format == "png"
	type candidate struct {
		scale float64
		img   image.Image
	}
	scales := []float64{1, 0.8, 0.65, 0.5, 0.35}
	for _, scale := range scales {
		candidateImg := base
		cw, ch := w, h
		if scale < 1 {
			cw = max(1, int(float64(w)*scale))
			ch = max(1, int(float64(h)*scale))
			candidateImg = resizeTo(base, cw, ch)
		}
		if preferPNG {
			var buf bytes.Buffer
			if err := png.Encode(&buf, candidateImg); err == nil && buf.Len() <= maxImageEncoded {
				return preparedImage{Data: buf.Bytes(), MimeType: "image/png", Width: cw, Height: ch}, nil
			}
		}
		for _, quality := range []int{85, 75, 60, 45} {
			var buf bytes.Buffer
			if err := jpeg.Encode(&buf, candidateImg, &jpeg.Options{Quality: quality}); err != nil {
				continue
			}
			if buf.Len() <= maxImageEncoded {
				return preparedImage{Data: buf.Bytes(), MimeType: "image/jpeg", Width: cw, Height: ch}, nil
			}
		}
	}
	return preparedImage{}, errors.New("image could not be encoded within the size limit")
}

func downscaleImage(src image.Image, maxW, maxH int) image.Image {
	b := src.Bounds()
	w, h := b.Dx(), b.Dy()
	if w <= maxW && h <= maxH {
		return src
	}
	scale := 1.0
	if w > maxW {
		scale = float64(maxW) / float64(w)
	}
	if h > maxH {
		if s := float64(maxH) / float64(h); s < scale {
			scale = s
		}
	}
	nw := max(1, int(float64(w)*scale))
	nh := max(1, int(float64(h)*scale))
	return resizeTo(src, nw, nh)
}

func resizeTo(src image.Image, w, h int) image.Image {
	dst := image.NewRGBA(image.Rect(0, 0, w, h))
	draw.CatmullRom.Scale(dst, dst.Bounds(), src, src.Bounds(), draw.Src, nil)
	return dst
}
