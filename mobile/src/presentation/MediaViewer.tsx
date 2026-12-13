import React, {memo, useEffect, useLayoutEffect, useMemo, useRef, useState} from 'react';
import {
  ActivityIndicator, Animated, Easing, Image, PanResponder, Pressable,
  StyleSheet, Text, View, requireNativeComponent, useWindowDimensions, type ViewProps,
} from 'react-native';
import {useSafeAreaInsets} from 'react-native-safe-area-context';
import {storage} from '../composition';
import type {StoredFile} from '../domain/models';
import {dateLabel} from './CatalogDatePicker';

type Direction = -1 | 1;
type Point = {x: number; y: number};
type MediaSource = ReturnType<typeof storage.api.mediaSource>;
const Video = requireNativeComponent<ViewProps & {source: MediaSource}>('StorageVideo');
const origin = {x: 0, y: 0};
const distance = ([first, second]: readonly {pageX: number; pageY: number}[]) =>
  first && second ? Math.hypot(first.pageX - second.pageX, first.pageY - second.pageY) : 0;
const clamp = (value: number, min: number, max: number) => Math.min(max, Math.max(min, value));

const MediaPage = memo(function MediaPage({file, active}: {file: StoredFile; active: boolean}) {
  const full = useMemo(() => storage.api.mediaSource(file), [file]);
  const thumb = useMemo(() => storage.api.mediaSource(file, true), [file]);
  const [loaded, setLoaded] = useState(false);
  const [failed, setFailed] = useState(false);
  const [retry, setRetry] = useState(0);

  if (file.media_kind === 'video' && active) return <Video source={full} style={styles.fill}/>;
  return <View style={styles.fill}>
    {!loaded && file.thumbnail_state === 'ready' &&
      <Image source={thumb} resizeMode="contain" fadeDuration={0} style={StyleSheet.absoluteFill}/>}
    {file.media_kind === 'photo' && <Image key={retry} source={full} resizeMode="contain" resizeMethod="resize"
      resizeMultiplier={2} fadeDuration={0} onLoad={() => setLoaded(true)} onError={() => setFailed(true)}
      style={StyleSheet.absoluteFill}/>}
    {active && !loaded && !failed && file.thumbnail_state !== 'ready' &&
      <ActivityIndicator color="#aaa" style={StyleSheet.absoluteFill}/>}
    {active && failed && <View pointerEvents="box-none" style={styles.imageMessage}>
      <Pressable accessibilityRole="button" onPress={() => {setFailed(false); setRetry(value => value + 1);}}
        style={styles.retry}><Text style={styles.primary}>Повторить загрузку</Text></Pressable>
    </View>}
  </View>;
});

export function MediaViewer({files, activeId, hasPrevious, hasNext, onChange, onPage, onClose, onInfo, onDownload}: {
  files: StoredFile[];
  activeId: string;
  hasPrevious: boolean;
  hasNext: boolean;
  onChange: (id: string) => void;
  onPage: (direction: Direction) => Promise<boolean | undefined>;
  onClose: () => void;
  onInfo: (file: StoredFile) => void;
  onDownload: (file: StoredFile) => void;
}) {
  const {width} = useWindowDimensions();
  const insets = useSafeAreaInsets();
  const index = files.findIndex(file => file.id === activeId);
  const active = files[index];
  const previous = files[index - 1];
  const next = files[index + 1];
  const photo = active?.media_kind === 'photo';
  const [controls, setControls] = useState(true);
  const [stageHeight, setStageHeight] = useState(0);
  const [waiting, setWaiting] = useState<Direction | null>(null);
  const translation = useRef(new Animated.Value(0)).current;
  const scale = useRef(new Animated.Value(1)).current;
  const x = useRef(new Animated.Value(0)).current;
  const y = useRef(new Animated.Value(0)).current;
  const transform = useRef({zoom: 1, pan: origin});
  const swipe = useRef({zoom: 1, pan: origin, span: 0, pinched: false});
  const moving = useRef(false);
  const pageRequest = useRef<Direction | null>(null);
  const preload = useRef<{direction: Direction; request: Promise<boolean | undefined>} | null>(null);
  const prefetched = useRef(new Set<string>());
  const tap = useRef<ReturnType<typeof setTimeout> | null>(null);
  const live = useRef(true);

  function position(zoom: number, pan: Point) {
    const limitX = width * (zoom - 1) / 2;
    const limitY = stageHeight * (zoom - 1) / 2;
    const bounded = {x: clamp(pan.x, -limitX, limitX), y: clamp(pan.y, -limitY, limitY)};
    transform.current = {zoom, pan: bounded};
    scale.setValue(zoom);
    x.setValue(bounded.x);
    y.setValue(bounded.y);
  }

  useLayoutEffect(() => {
    translation.setValue(0);
    position(1, origin);
    moving.current = false;
  }, [activeId, width]);

  useEffect(() => {
    live.current = true;
    return () => {
      live.current = false;
      translation.stopAnimation();
      if (tap.current) clearTimeout(tap.current);
    };
  }, [translation]);

  function slide(direction: Direction, target: StoredFile) {
    if (moving.current) return;
    if (tap.current) {clearTimeout(tap.current); tap.current = null;}
    moving.current = true;
    Animated.timing(translation, {
      toValue: -direction * width, duration: 230, easing: Easing.out(Easing.cubic), useNativeDriver: true,
    }).start(({finished}) => {
      if (finished && live.current) onChange(target.id);
      else moving.current = false;
    });
  }

  function revert() {
    Animated.timing(translation, {toValue: 0, duration: 170, easing: Easing.out(Easing.cubic), useNativeDriver: true}).start();
  }

  function move(direction: Direction) {
    if (!active || moving.current || pageRequest.current) {revert(); return;}
    const target = direction === -1 ? previous : next;
    if (target) {slide(direction, target); return;}
    revert();
    if (!(direction === -1 ? hasPrevious : hasNext)) return;
    pageRequest.current = direction;
    setWaiting(direction);
    const request = preload.current?.direction === direction ? preload.current.request : onPage(direction);
    void request.then(added => {
      if (live.current) {
        pageRequest.current = null;
        if (!added) setWaiting(null);
      }
    });
  }

  useEffect(() => {
    if (!waiting) return;
    const target = waiting === -1 ? previous : next;
    if (target) {setWaiting(null); slide(waiting, target);}
  }, [waiting, previous, next]);

  useEffect(() => {
    const direction = hasNext && files.length - index <= 3 ? 1 : hasPrevious && index < 2 ? -1 : null;
    const edge = direction === 1 ? files.at(-1)?.id : files[0]?.id;
    const key = direction + ':' + edge;
    if (direction && edge && !prefetched.current.has(key)) {
      prefetched.current.add(key);
      const request = onPage(direction);
      const pending = {direction: direction as Direction, request};
      preload.current = pending;
      void request.finally(() => {if (preload.current === pending) preload.current = null;});
    }
  }, [files, index, hasNext, hasPrevious]);

  const responder = PanResponder.create({
    onStartShouldSetPanResponder: () => photo && !moving.current,
    onMoveShouldSetPanResponderCapture: (_, gesture) => !moving.current && (photo
      ? gesture.numberActiveTouches > 1
      : Math.abs(gesture.dx) > 14 && Math.abs(gesture.dx) > Math.abs(gesture.dy) * 1.4 &&
        gesture.y0 < insets.top + 70 + stageHeight - 80),
    onPanResponderGrant: () => {
      translation.stopAnimation();
      swipe.current = {...transform.current, span: 0, pinched: false};
    },
    onPanResponderMove: (event, gesture) => {
      const current = swipe.current;
      const span = distance(event.nativeEvent.touches);
      if (photo && span > 0) {
        if (!current.span) current.span = span;
        current.pinched = true;
        position(clamp(current.zoom * span / current.span, 1, 5), transform.current.pan);
        translation.setValue(0);
      } else if (transform.current.zoom > 1) {
        position(transform.current.zoom, {x: current.pan.x + gesture.dx, y: current.pan.y + gesture.dy});
      } else if (!current.pinched) {
        const hasNeighbor = gesture.dx > 0 ? previous || hasPrevious : next || hasNext;
        translation.setValue(clamp(gesture.dx * (hasNeighbor ? 1 : 0.22), -width, width));
      }
    },
    onPanResponderRelease: (_, gesture) => {
      const horizontal = Math.abs(gesture.dx) > Math.abs(gesture.dy);
      if (!swipe.current.pinched && transform.current.zoom === 1 && horizontal &&
          (Math.abs(gesture.dx) > Math.min(92, width * 0.24) || Math.abs(gesture.dx) > 18 && Math.abs(gesture.vx) > 0.55)) {
        move(gesture.dx < 0 ? 1 : -1);
        return;
      }
      revert();
      if (!photo || swipe.current.pinched || Math.abs(gesture.dx) + Math.abs(gesture.dy) > 10) return;
      if (tap.current) {
        clearTimeout(tap.current);
        tap.current = null;
        position(transform.current.zoom > 1 ? 1 : 2.5, origin);
      } else {
        tap.current = setTimeout(() => {tap.current = null; setControls(value => !value);}, 240);
      }
    },
    onPanResponderTerminate: revert,
  });

  if (!active) return null;
  const arrow = (direction: Direction) => {
    const disabled = direction === -1 ? !previous && !hasPrevious : !next && !hasNext;
    return <Pressable accessibilityRole="button" accessibilityLabel={direction === -1 ? 'Предыдущий файл' : 'Следующий файл'}
      disabled={disabled} onPress={() => move(direction)} style={({pressed}) => [styles.iconButton, {opacity: disabled ? 0.25 : pressed ? 0.6 : 1}]}>
      <Text style={styles.arrow}>{direction === -1 ? '‹' : '›'}</Text>
    </Pressable>;
  };
  return <View accessibilityViewIsModal style={[styles.viewer, {paddingTop: insets.top, paddingBottom: insets.bottom}]}>
    <View pointerEvents={controls ? 'auto' : 'none'} importantForAccessibility={controls ? 'auto' : 'no-hide-descendants'}
      style={[styles.header, !controls && styles.hidden]}>
      <Pressable accessibilityRole="button" accessibilityLabel="Закрыть просмотр" onPress={onClose} style={styles.iconButton}>
        <Text style={styles.icon}>×</Text>
      </Pressable>
      <View style={styles.caption}>
        <Text numberOfLines={1} style={styles.title}>{dateLabel(active.storage_date)}</Text>
        <Text numberOfLines={1} style={styles.filename}>{active.original_name}</Text>
      </View>
      <Pressable accessibilityRole="button" accessibilityLabel="Действия с файлом" onPress={() => onInfo(active)} style={styles.iconButton}>
        <Text style={styles.icon}>⋯</Text>
      </Pressable>
    </View>
    <View style={styles.stage} onLayout={event => setStageHeight(event.nativeEvent.layout.height)} {...responder.panHandlers}>
      <Animated.View style={[StyleSheet.absoluteFill, {transform: [{translateX: translation}]}]}>
        {[previous, active, next].map((file, slot) => file && <Animated.View key={file.id}
          pointerEvents={slot === 1 ? 'auto' : 'none'}
          importantForAccessibility={slot === 1 ? 'auto' : 'no-hide-descendants'}
          style={[styles.page, {left: (slot - 1) * width, width},
            slot === 1 && photo && {transform: [{translateX: x}, {translateY: y}, {scale}]}]}>
          <MediaPage file={file} active={slot === 1}/>
        </Animated.View>)}
      </Animated.View>
      {waiting && <View pointerEvents="none" style={styles.waiting}><ActivityIndicator color="#fff"/></View>}
    </View>
    <View pointerEvents={controls ? 'auto' : 'none'} importantForAccessibility={controls ? 'auto' : 'no-hide-descendants'}
      style={[styles.footer, !controls && styles.hidden]}>
      {arrow(-1)}
      <Pressable accessibilityRole="button" accessibilityLabel="Сохранить на устройство" onPress={() => onDownload(active)}
        style={({pressed}) => [styles.download, {opacity: pressed ? 0.65 : 1}]}>
        <Text style={styles.primary}>↓  Сохранить</Text>
      </Pressable>
      {arrow(1)}
    </View>
  </View>;
}

const styles = StyleSheet.create({
  viewer: {...StyleSheet.absoluteFill, backgroundColor: '#0B0B0D', zIndex: 5},
  fill: {flex: 1},
  header: {height: 70, flexDirection: 'row', alignItems: 'center', gap: 12, paddingHorizontal: 14},
  caption: {flex: 1, minWidth: 0, alignItems: 'center', gap: 4},
  title: {fontSize: 16, fontWeight: '600', color: '#FAFAFB'},
  filename: {fontSize: 12, color: '#BABAC2'},
  stage: {flex: 1, overflow: 'hidden', backgroundColor: '#050506'},
  page: {position: 'absolute', top: 0, bottom: 0},
  footer: {height: 72, flexDirection: 'row', alignItems: 'center', justifyContent: 'space-between', paddingHorizontal: 16},
  hidden: {opacity: 0},
  iconButton: {width: 46, height: 46, borderRadius: 23, alignItems: 'center', justifyContent: 'center', backgroundColor: '#222228'},
  icon: {fontSize: 27, color: '#FAFAFB', includeFontPadding: false},
  arrow: {fontSize: 32, color: '#FAFAFB', includeFontPadding: false},
  download: {paddingHorizontal: 18, minHeight: 44, justifyContent: 'center', borderRadius: 22, backgroundColor: '#222228'},
  primary: {fontSize: 14, fontWeight: '600', color: '#FAFAFB'},
  imageMessage: {...StyleSheet.absoluteFill, alignItems: 'center', justifyContent: 'center'},
  retry: {padding: 14, borderRadius: 10, backgroundColor: '#222228'},
  waiting: {position: 'absolute', backgroundColor: '#222228', bottom: 12, alignSelf: 'center', borderRadius: 20, padding: 8},
});
