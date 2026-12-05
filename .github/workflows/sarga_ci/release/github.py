from dataclasses import dataclass, field
import json
import os
import re
from pathlib import Path
from typing import Any, Iterator
from urllib.error import HTTPError, URLError
from urllib.parse import urlencode
from urllib.request import Request, urlopen


class GitHubRequestError(ValueError):
    def __init__(self, path: str, status: int) -> None:
        super().__init__(f"GitHub request for {path} failed with HTTP {status}")
        self.status = status


@dataclass(frozen=True)
class GitHubRepository:
    api: str
    name: str
    token: str = field(repr=False)
    uploads_api: str = "https://uploads.github.com"

    @classmethod
    def from_environment(cls) -> "GitHubRepository":
        api, name, token = (os.environ[key] for key in ("GITHUB_API_URL", "GITHUB_REPOSITORY", "GH_TOKEN"))
        if not api.startswith("https://") or not re.fullmatch(r"[\w.-]+/[\w.-]+", name) or not token:
            raise ValueError("Invalid GitHub Actions repository credentials")
        return cls(api.rstrip("/"), name, token)

    def releases(self) -> Iterator[dict[str, Any]]:
        page = 1
        while True:
            batch = self._request(f"releases?per_page=100&page={page}")
            if not isinstance(batch, list) or not all(isinstance(item, dict) for item in batch):
                raise ValueError("GitHub returned an invalid release list")
            yield from batch
            if len(batch) < 100:
                return
            page += 1

    def owns_private_container(self, owner: str, package: str) -> bool:
        if self._api_request("user")["login"].casefold() != owner:
            raise ValueError(f"Sarga package discovery requires read access as {owner}")
        page = 1
        while True:
            batch = self._api_request(
                f"user/packages?package_type=container&visibility=private&per_page=100&page={page}"
            )
            if not isinstance(batch, list):
                raise ValueError("GitHub returned an invalid private container list")
            for item in batch:
                if item["name"] == package:
                    repository = item.get("repository") or {}
                    linked = repository.get("full_name", self.name)
                    if item["visibility"] != "private" or linked.casefold() != self.name.casefold():
                        raise ValueError("The Sarga package must be private and belong to Sarga")
                    return True
            if len(batch) < 100:
                return False
            page += 1

    def main_commit(self) -> str:
        return self._request("git/ref/heads/main")["object"]["sha"]

    def ci_run(self, run_id: int, attempt: int) -> dict[str, Any]:
        return self._request(f"actions/runs/{run_id}/attempts/{attempt}")

    def ci_runs(self, commit: str) -> list[dict[str, Any]]:
        return self._request(
            f"actions/workflows/ci.yml/runs?branch=main&head_sha={commit}&per_page=100"
        )["workflow_runs"]

    def ci_jobs(self, run_id: int, attempt: int) -> Iterator[dict[str, Any]]:
        page = 1
        while True:
            result = self._request(f"actions/runs/{run_id}/attempts/{attempt}/jobs?per_page=100&page={page}")
            jobs = result["jobs"]
            yield from jobs
            if len(jobs) < 100:
                return
            page += 1

    def dispatch_ci(self) -> int:
        response = self._request("actions/workflows/ci.yml/dispatches", {"ref": "main", "inputs": {}})
        return int(response["workflow_run_id"])

    def dispatch_release(self, inputs: dict[str, str]) -> None:
        self._request("actions/workflows/release.yml/dispatches", {"ref": "main", "inputs": inputs})

    def dispatch_candidate(self, inputs: dict[str, str]) -> None:
        self._request("actions/workflows/candidate.yml/dispatches", {"ref": "main", "inputs": inputs})

    def run_artifacts(self, run_id: int, name: str) -> list[dict[str, Any]]:
        query = urlencode({"name": name, "per_page": 100})
        page = self._request(f"actions/runs/{run_id}/artifacts?{query}")
        if page["total_count"] != len(page["artifacts"]):
            raise ValueError(f"GitHub returned an incomplete artifact list for {name}")
        return page["artifacts"]

    def tag_commit(self, tag: str) -> str | None:
        try:
            target = self._request(f"git/ref/tags/{tag}")["object"]
        except GitHubRequestError as error:
            if error.status == 404:
                return None
            raise
        visited = set()
        while target["type"] == "tag":
            sha = target["sha"]
            if sha in visited:
                raise ValueError(f"GitHub returned a circular tag reference for {tag}")
            visited.add(sha)
            target = self._request(f"git/tags/{sha}")["object"]
        if target["type"] != "commit":
            raise ValueError(f"{tag} does not identify a Git commit")
        return target["sha"]

    def create_tag(self, tag: str, commit: str) -> None:
        self._request("git/refs", {"ref": f"refs/tags/{tag}", "sha": commit})

    def create_release_draft(self, record: dict[str, Any]) -> dict[str, Any]:
        return self._request("releases", record)

    def publish_release_draft(self, release_id: int) -> dict[str, Any]:
        return self._request(f"releases/{release_id}", {"draft": False}, method="PATCH")

    def release_assets(self, release_id: int) -> Iterator[dict[str, Any]]:
        page = 1
        while True:
            batch = self._request(f"releases/{release_id}/assets?per_page=100&page={page}")
            yield from batch
            if len(batch) < 100:
                return
            page += 1

    def delete_empty_asset(self, asset_id: int) -> None:
        self._request(f"releases/assets/{asset_id}", method="DELETE")

    def upload_release_asset(self, release_id: int, asset: Path) -> dict[str, Any]:
        query = urlencode({"name": asset.name})
        path = f"repos/{self.name}/releases/{release_id}/assets?{query}"
        return self._send(f"{self.uploads_api}/{path}", path, asset.read_bytes(),
                          "application/octet-stream", "POST", timeout=120)

    def _request(self, path: str, body: dict[str, Any] | None = None, *, method: str | None = None) -> Any:
        return self._api_request(f"repos/{self.name}/{path}", body, method=method)

    def _api_request(self, path: str, body: dict[str, Any] | None = None, *, method: str | None = None) -> Any:
        data = json.dumps(body).encode() if body is not None else None
        return self._send(f"{self.api}/{path}", path, data, "application/json", method)

    def _send(self, url: str, path: str, data: bytes | None, content_type: str,
              method: str | None, *, timeout: int = 15) -> Any:
        request = Request(url, data=data, method=method, headers={
            "Accept": "application/vnd.github+json",
            "Content-Type": content_type,
            "X-GitHub-Api-Version": "2026-03-10",
        })
        request.add_unredirected_header("Authorization", f"Bearer {self.token}")
        try:
            with urlopen(request, timeout=timeout) as response:
                return None if response.status == 204 else json.load(response)
        except HTTPError as error:
            status = error.code
            error.close()
            raise GitHubRequestError(path, status) from error
        except URLError as error:
            raise ValueError(f"GitHub request for {path} failed: {error.reason}") from error
