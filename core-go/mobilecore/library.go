package mobilecore

import (
	"errors"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"strings"
)

// libraryPrefix keeps the image library off the PXE file root: /iso/<archive> boots a whole
// image with sanboot, /iso/<archive>/<inner path> streams one file out of it for wimboot.
const libraryPrefix = "/iso/"

func newLibraryHandler(libraryRoot string) http.HandlerFunc {
	return func(response http.ResponseWriter, request *http.Request) {
		if request.Method != http.MethodGet && request.Method != http.MethodHead {
			response.WriteHeader(http.StatusMethodNotAllowed)
			return
		}
		if libraryRoot == "" {
			http.NotFound(response, request)
			return
		}
		archive, inner, _ := strings.Cut(strings.TrimPrefix(request.URL.Path, libraryPrefix), "/")
		if archive == "" {
			http.NotFound(response, request)
			return
		}
		path, err := safeReadPath(libraryRoot, archive)
		if err != nil {
			http.NotFound(response, request)
			return
		}
		file, err := os.Open(path)
		if err != nil {
			http.NotFound(response, request)
			return
		}
		defer file.Close()
		info, err := file.Stat()
		if err != nil {
			http.NotFound(response, request)
			return
		}
		response.Header().Set("X-Content-Type-Options", "nosniff")
		response.Header().Set("Content-Type", "application/octet-stream")
		if inner == "" {
			response.Header().Set("Content-Disposition", "inline; filename="+quoteContentName(info.Name()))
			http.ServeContent(response, request, info.Name(), info.ModTime(), file)
			return
		}
		volume, err := openISOVolume(file)
		if err != nil {
			http.NotFound(response, request)
			return
		}
		entry, err := volume.find(inner)
		if err != nil {
			if errors.Is(err, os.ErrNotExist) {
				http.NotFound(response, request)
				return
			}
			http.NotFound(response, request)
			return
		}
		var seeker io.ReadSeeker = volume.section(entry)
		response.Header().Set("Content-Disposition", "inline; filename="+quoteContentName(filepath.Base(inner)))
		http.ServeContent(response, request, filepath.Base(inner), info.ModTime(), seeker)
	}
}

func quoteContentName(name string) string {
	return "\"" + strings.NewReplacer("\\", "_", "\"", "_").Replace(name) + "\""
}
