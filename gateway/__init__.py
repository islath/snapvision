"""SnapVision Gateway — installable cross-platform media/control gateway.

Run server:       python -m snapvision_gateway   (or console script snapvision-gateway)
Use HTTP SDK:     from snapvision_gateway import GatewayClient
Use raw RGB shm:  from snapvision_gateway import RawFrameClient
"""
from .raw_frame_client import RawFrameClient
from .gateway_client import GatewayClient

__all__ = ["GatewayClient", "RawFrameClient"]
__version__ = "0.9.0"
