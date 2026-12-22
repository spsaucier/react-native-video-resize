import { TurboModuleRegistry, type CodegenTypes, type TurboModule } from 'react-native';

// React Native 0.76-0.79 codegen only recognises event emitters by the bare name
// `EventEmitter`, not as `CodegenTypes.EventEmitter`.
type EventEmitter<T> = CodegenTypes.EventEmitter<T>;

export type NativeResizeOptions = {
  maxWidth: number;
  maxHeight: number;
  format?: string;
  quality?: number;
};

export type NativeResizeResult = {
  path: string;
  width: number;
  height: number;
  status: string;
};

export type NativeResizeProgress = {
  jobId: string;
  progress: number;
};

export interface Spec extends TurboModule {
  // Object keeps the generated native signatures on NSDictionary / ReadableMap,
  // which the hand-written iOS and Android modules implement directly.
  resizeFile(path: string, options: Object, jobId: string): Promise<Object>;
  readonly onProgress: EventEmitter<NativeResizeProgress>;
}

export default TurboModuleRegistry.get<Spec>('VideoResize');
