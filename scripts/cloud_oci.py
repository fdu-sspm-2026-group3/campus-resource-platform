"""Verify original OCI bytes and Docker diff IDs; never synthesize registry provenance."""
import gzip
import hashlib
import io
import json
from pathlib import Path
import re
import tarfile
from cloud_config import Failure

MAX_ARCHIVE = 4 * 1024**3
MAX_LAYER = 2 * 1024**3


def digest(data):
    return "sha256:" + hashlib.sha256(data).hexdigest()


def file_digest(path):
    hashed = hashlib.sha256()
    with Path(path).open("rb") as stream:
        while chunk := stream.read(1_048_576):
            hashed.update(chunk)
    return hashed.hexdigest()


def descriptor_checked(value):
    if (not isinstance(value, dict) or not re.fullmatch(r"sha256:[a-f0-9]{64}", value.get("digest", ""))
            or type(value.get("size")) is not int or not 0 <= value["size"] <= MAX_LAYER):
        raise Failure("INVALID_OCI_DESCRIPTOR")
    return value


def blob(folder, descriptor):
    descriptor_checked(descriptor)
    path = folder / "blobs/sha256" / descriptor["digest"].split(":")[1]
    if (not path.is_file() or path.stat().st_size != descriptor["size"]
            or "sha256:" + file_digest(path) != descriptor["digest"]):
        raise Failure("OCI_BLOB_HASH_MISMATCH")
    return path


def config_checked(config, layers):
    expected = config.get("rootfs", {}).get("diff_ids")
    if (config.get("os") != "linux" or config.get("architecture") != "amd64"
            or not isinstance(expected, list) or len(expected) != len(layers)
            or config.get("rootfs", {}).get("type", "layers") != "layers"):
        raise Failure("OCI_AMD64_CONFIG_REQUIRED")
    actual = [digest(layer) if isinstance(layer, bytes) else "sha256:" + file_digest(layer) for layer in layers]
    if actual != expected:
        raise Failure("OCI_DIFF_ID_MISMATCH")


def read_json(path, limit=2_097_152):
    if not path.is_file() or path.stat().st_size > limit:
        raise Failure("INVALID_OCI_JSON")
    try:
        value = json.loads(path.read_bytes())
        if not isinstance(value, dict):
            raise ValueError()
        return value
    except (ValueError, OSError):
        raise Failure("INVALID_OCI_JSON") from None


def unpack(archive, folder):
    folder.mkdir(mode=0o700)
    with tarfile.open(archive, "r:") as bundle:
        members = bundle.getmembers()
        names = [member.name for member in members]
        if len(names) != len(set(names)) or sum(member.size for member in members) > MAX_ARCHIVE:
            raise Failure("INVALID_OCI_ARCHIVE")
        for member in members:
            if (not member.isfile() or member.size < 0 or member.size > MAX_LAYER
                    or member.name not in ("oci-layout", "index.json", "source.json")
                    and not re.fullmatch(r"blobs/sha256/[a-f0-9]{64}", member.name)):
                raise Failure("UNSAFE_OCI_ARCHIVE_PATH")
            output = folder / member.name
            output.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
            with bundle.extractfile(member) as source, output.open("xb") as destination:
                while chunk := source.read(1_048_576):
                    destination.write(chunk)


def verify(archive, checksum, reference, folder):
    archive, folder = Path(archive), Path(folder)
    if (not re.fullmatch(r"[a-f0-9]{64}", checksum or "") or archive.stat().st_size > MAX_ARCHIVE
            or file_digest(archive) != checksum or not re.fullmatch(r".+@sha256:[a-f0-9]{64}", reference or "")):
        raise Failure("OCI_ARCHIVE_HASH_MISMATCH")
    unpack(archive, folder)
    if read_json(folder / "oci-layout") != {"imageLayoutVersion": "1.0.0"}:
        raise Failure("INVALID_OCI_LAYOUT")
    source = read_json(folder / "source.json")
    if source != {"reference": reference, "platform": "linux/amd64"}:
        raise Failure("OCI_SOURCE_MISMATCH")
    index = read_json(folder / "index.json")
    descriptors = index.get("manifests")
    if index.get("schemaVersion") != 2 or not isinstance(descriptors, list) or len(descriptors) != 1:
        raise Failure("OCI_SINGLE_MANIFEST_REQUIRED")
    manifest_descriptor = descriptor_checked(descriptors[0])
    if manifest_descriptor["digest"] != reference.split("@")[1]:
        raise Failure("OCI_MANIFEST_DIGEST_MISMATCH")
    manifest = read_json(blob(folder, manifest_descriptor))
    if manifest.get("schemaVersion") != 2 or "manifests" in manifest:
        raise Failure("OCI_SINGLE_MANIFEST_REQUIRED")
    config_descriptor = descriptor_checked(manifest.get("config"))
    config_path = blob(folder, config_descriptor)
    layers = manifest.get("layers")
    if not isinstance(layers, list) or len(layers) > 128:
        raise Failure("INVALID_OCI_LAYERS")
    raw_layers = []
    allowed = {"application/vnd.oci.image.layer.v1.tar+gzip", "application/vnd.docker.image.rootfs.diff.tar.gzip",
               "application/vnd.oci.image.layer.v1.tar"}
    for number, descriptor in enumerate(layers):
        media = descriptor.get("mediaType")
        if media not in allowed:
            raise Failure("UNSUPPORTED_OCI_LAYER_COMPRESSION")
        path = blob(folder, descriptor)
        raw = folder / ("layer-" + str(number) + ".tar")
        opener = gzip.open if media.endswith(("gzip", ".gzip")) else Path.open
        size = 0
        with opener(path, "rb") as source, raw.open("xb") as output:
            while chunk := source.read(1_048_576):
                size += len(chunk)
                if size > MAX_LAYER:
                    raise Failure("OCI_LAYER_TOO_LARGE")
                output.write(chunk)
        raw_layers.append(raw)
    config_checked(read_json(config_path), raw_layers)
    return {"reference": reference, "platform": "linux/amd64", "imageId": config_descriptor["digest"],
            "archiveSha256": checksum, "config": str(config_path), "layers": list(map(str, raw_layers)),
            "diffIds": read_json(config_path)["rootfs"]["diff_ids"],
            "localTag": "csp-offline-base:sha256-" + config_descriptor["digest"].split(":")[1]}


def docker_archive(proof, output):
    output = Path(output)
    config_name = proof["imageId"].split(":")[1] + ".json"
    layer_names = ["layer-" + str(index) + "/layer.tar" for index in range(len(proof["layers"]))]
    manifest = json.dumps([{"Config": config_name, "RepoTags": [proof["localTag"]], "Layers": layer_names}]).encode()
    with tarfile.open(output, "x") as archive:
        archive.add(proof["config"], arcname=config_name, recursive=False)
        for path, name in zip(proof["layers"], layer_names):
            archive.add(path, arcname=name, recursive=False)
        row = tarfile.TarInfo("manifest.json")
        row.size = len(manifest)
        archive.addfile(row, io.BytesIO(manifest))
    return output


def loaded_checked(proof, image, saved):
    # Docker 29 containerd uses a manifest digest for .Id; classic Docker uses config digest.
    # Inspect the local image and re-export its exact config before accepting the actual .Id.
    if (image.get("Os") != "linux" or image.get("Architecture") != "amd64"
            or image.get("RootFS", {}).get("Layers") != proof["diffIds"]
            or not re.fullmatch(r"sha256:[a-f0-9]{64}", image.get("Id", ""))):
        raise Failure("OFFLINE_IMPORTED_IMAGE_MISMATCH")
    with tarfile.open(saved, "r:") as archive:
        manifest = json.load(archive.extractfile("manifest.json"))
        if not isinstance(manifest, list) or len(manifest) != 1:
            raise Failure("INVALID_DOCKER_SAVED_MANIFEST")
        name = manifest[0].get("Config", "")
        if ".." in Path(name).parts or Path(name).is_absolute():
            raise Failure("INVALID_DOCKER_SAVED_CONFIG")
        member = archive.getmember(name)
        if member.size > 2_097_152 or not member.isfile():
            raise Failure("INVALID_DOCKER_SAVED_CONFIG")
        config = archive.extractfile(member).read()
        if digest(config) != proof["imageId"]:
            raise Failure("OFFLINE_IMPORTED_CONFIG_MISMATCH")
    return image["Id"]
