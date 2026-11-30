# Release notes

One file per release, named after the version without the `v` (`1.3.3.md`). Write it before
tagging: the release workflow creates the draft GitHub release with the title
`Fasti BPM <version>` and this file as its notes, and attaches the SBOM. Then publish that draft
from the Releases page ("Edit" on the draft card, then "Publish release") or with
`gh release edit v<version> --draft=false`. Do not open `releases/edit/v<version>` while the
release is still a draft: GitHub starts a second release from that page.
