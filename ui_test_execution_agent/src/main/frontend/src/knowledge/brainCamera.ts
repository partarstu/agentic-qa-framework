/*
 * Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
 * SPDX-License-Identifier: AGPL-3.0-only
 * Full license text and warranty disclaimer: LICENSE in the repository root.
 */
import { Vector3 } from 'three';

export interface Box {
  x: [number, number];
  y: [number, number];
  z: [number, number];
}

export interface Framing {
  centre: Vector3;
  distance: number;
}

const ARRIVAL_TOLERANCE = 0.5;

/** The orbit centre and camera distance from which the box fills a view of the given vertical field, with `margin` room around it. */
export function framing(box: Box, fovDegrees: number, margin: number, minDistance: number): Framing {
  const centre = new Vector3((box.x[0] + box.x[1]) / 2, (box.y[0] + box.y[1]) / 2, (box.z[0] + box.z[1]) / 2);
  const radius = Math.max(box.x[1] - box.x[0], box.y[1] - box.y[0], box.z[1] - box.z[0]) / 2;
  return { centre, distance: Math.max(minDistance, (radius / Math.tan((fovDegrees * Math.PI) / 360)) * margin) };
}

/**
 * Moves the orbit target and the camera one eased frame towards the goal, keeping the viewing direction and, once the operator has
 * zoomed, their distance; returns whether the goal is reached.
 */
export function stepTowards(target: Vector3, position: Vector3, goal: Framing, easing: number, keepDistance: boolean): boolean {
  const offset = position.clone().sub(target);
  const current = offset.length();
  const distance = keepDistance ? current : current + (goal.distance - current) * easing;
  target.lerp(goal.centre, easing);
  position.copy(target).add(offset.setLength(distance));
  return target.distanceTo(goal.centre) < ARRIVAL_TOLERANCE && (keepDistance || Math.abs(distance - goal.distance) < ARRIVAL_TOLERANCE);
}
